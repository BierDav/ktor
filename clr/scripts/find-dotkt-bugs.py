#!/usr/bin/env python3
"""Finds code that DotKt 0.9.41 compiles without an error but gets wrong at run time.

Usage: python3 find-dotkt-bugs.py <obj directory>...     after a normal build; any parent directory works too.
Reads BIR, the compiler's own input (msgpack or JSON), and the inline functions in the DotKt assemblies that the build
referenced. Build first: it reads what the last build left behind, not the sources.
Exits 0 when everything is clean, 1 when a site must be rewritten, 2 when something could not be checked. Lines starting
with `look` are only suspicious.

moved      In a suspend function that suspends, or in any suspend lambda: `for` over an IntRange, `downTo` or an array, also
           inside an inline function such as `repeat`, without a suspend call in its body. An expression in the body that
           contains return, throw, break, continue or a jump runs once, before the loop: `x ?: return`, `x!!`, `require(..)`,
           `if (c) return else x`, `run { if (c) return@run a; b }`, an inline helper with an `if`. If it uses the loop
           variable, the build fails instead. Use separate statements, `val n = x(); if (n == null) return`, or `while`.
order      The same move without a loop: in `f(a(), b() ?: return)`, b() runs before a(). Only wrong if the order matters.
           Put a() in a val first.
lost       `add(fetch())`, where `add` is a local function that writes a `var` of the function around it, and an argument or the
           receiver contains a suspend call: the write is lost. Put the argument in a val first, or make `add` a lambda.

mixed      `int + long > x`: arithmetic whose left operand is narrower than its result, used directly in a comparison,
           gets the left operand's type (InvalidCastException). Put the wider operand first.
try-loop   A suspend call inside `try` inside a loop runs once; later iterations reuse its first result. Move the
           whole try into a suspend function. A callee marked `?` is inlined and may contain a loop or a try.
elvis      `a ?: b` with a nullable primitive `a` and a `b` of another type: garbage or InvalidProgramException.
           Use `if (a != null) a else b`. `a ?: return`, `?: throw` and `?: error(..)` are right.
substring  `s.substring(n)` passed directly to a CharSequence parameter, as in s.substring(n).split(' '):
           EntryPointNotFoundException. Put it in a val or use substring(n, s.length).
identity   `===` or `!==` where a side is a nullable enum, number, Boolean or Char: two different values count as identical, or a
           value not as identical to itself. An enum compared with an `Any` or a generic value is never identical. Use `==`.
           Only enums that DotKt turns into .NET enums: without constructor parameters, members or interfaces. Comparing with
           null is right. The same goes for compareAndSet on an AtomicReference or atomicfu's AtomicRef that holds such a
           value: it always fails, and `update` never ends. Use an AtomicInt with the ordinal. `look`: a generic `===`, wrong if the type argument is such a type. Not found: Any === Any.
sam        A function value or reference passed where a fun interface is expected: InvalidCastException or EntryPointNotFoundException, or an error of
           bir2cir when the interface is in another assembly. Pass a lambda that calls it: `{ handler(it) }`.
"""
import json,sys,pathlib,re,struct,uuid,zlib,threading,multiprocessing
LOOPERS={'forEach','repeat','map','mapTo','mapNotNull','filter','forEachIndexed','any','all','none','firstOrNull','first','fold','flatMap','onEach','associate','associateWith','consumeEach','sumOf','collect','mapIndexed','firstNotNullOfOrNull','find'}
TRIERS={'runCatching','use','withLock','withPermit','useInstance','useBuffer','consume','synchronized'}
PLAIN={'let','also','apply','run','with','takeIf','takeUnless','buildString','buildList','suspendCoroutine','suspendCancellableCoroutine','require','check','requireNotNull','checkNotNull','ifEmpty','orEmpty','getOrElse','lazy','trace','error'}
hits=set()
def span(o,cur):
    s=o.get('span') or o.get('pos') if isinstance(o,dict) else None
    return (s['f'],s['l']) if isinstance(s,dict) and 'l' in s and 'f' in s else cur
def name(c):
    return str(c.get('callee') or '?').rsplit('.',1)[-1]
def walk(o,cur,loop,tr):
    """loop: innermost loop description or None; tr: a try inside that loop, or None"""
    if isinstance(o,list):
        ids={}
        for i,v in enumerate(o):
            if isinstance(v,dict) and v.get('k')=='label': ids[v['id']]=i
        ends={}
        def gotos(v,acc):
            if isinstance(v,dict):
                if v.get('k') in('goto','brIf'): acc.add(v['id'])
                if v.get('k') in('newSuspendLambda','newClosure','localFun','newSam'): return
                for w in v.values(): gotos(w,acc)
            elif isinstance(v,list):
                for w in v: gotos(w,acc)
        for i,v in enumerate(o):
            acc=set(); gotos(v,acc)
            for g in acc:
                if g in ids and ids[g]<=i: ends[ids[g]]=max(ends.get(ids[g],0),i)
        for i,v in enumerate(o):
            cur=span(v,cur) if isinstance(v,dict) else cur
            inl=any(a<=i<=b for a,b in ends.items())
            walk(v,cur,'loop' if inl else loop,None if inl else tr)
        return
    if not isinstance(o,dict): return
    cur=span(o,cur); k=o.get('k')
    if k in('newSuspendLambda','newClosure','localFun','newSam') or (k is None and 'body' in o and 'params' in o and 'ret' in o):
        for v in o.values(): walk(v,cur,None,None)
        return
    if o.get('suspendCall') and loop and tr:
        n=o.get('method') or o.get('id')
        hits.add((cur[0],cur[1],'direct' if loop=='loop' and tr=='try' else 'inline',f'loop={loop}',f'try={tr}',str(n)))
    if k in('forIn','forArray'):
        for a,v in o.items(): walk(v,cur,'loop' if a=='body' else loop,None if a=='body' else tr)
        return
    if k=='try':
        for a,v in o.items():
            walk(v,cur,loop,('try' if loop else None) if a=='body' else tr)
        return
    if k=='callInline':
        n=name(o)
        l2,t2=loop,tr
        if n in LOOPERS: l2,t2=n,None
        if n in TRIERS and l2: t2=n
        if n not in LOOPERS|TRIERS|PLAIN:
            if loop: t2=t2 or n+'?'        # unknown inline callee: may contain a try
            else: l2,t2=n+'?',None         # or a loop around the lambda
        if n in TRIERS and loop and o.get('suspendCall'): hits.add((cur[0],cur[1],'inline',f'loop={loop}',f'try={n}',n))
        for v in o.values(): walk(v,cur,l2,t2)
        return
    if k=='functionInvoke' and loop and tr and 'suspend": true' in json.dumps(o.get('invokedType')): hits.add((cur[0],cur[1],'inline-param',f'loop={loop}',f'try={tr}','invoke'))
    for v in o.values(): walk(v,cur,loop,tr)

PRIMITIVES={'kotlin.'+n for n in('Int','Long','Short','Byte','Char','Boolean','Float','Double','UInt','ULong','UShort','UByte')}
bad=set(); look=set()
def tname(t): return t.get('name') if isinstance(t,dict) and t.get('t')=='fqn' else ('nullable '+str(tname(t.get('of'))) if isinstance(t,dict) and t.get('t')=='nullable' else None)
def static_type(o):
    """name of an expression's type, 'never' for one that does not return, None if the BIR does not say"""
    if not isinstance(o,dict): return None
    k=o.get('k')
    if k in('throwExpr','returnExpr') or tname(o.get('sty'))=='kotlin.Nothing': return 'never'
    if k=='isInst': return 'kotlin.Boolean'
    if k=='nullableValue': return tname(o.get('elem'))
    if k in('nullableWrap','nullableNull'): return 'nullable '+str(tname(o.get('elem')))
    for a in('sty','type'):
        if isinstance(o.get(a),dict): return tname(o[a])
    if k=='valueBlock': return static_type(o.get('result'))
    if k=='primitiveOperation': return tname(o.get('ret'))
    if k=='irOperation' or k in('objEq','unaryOp','nullableHasValue'): return 'kotlin.Boolean'
    if k=='cond':
        a,b=static_type(o.get('then')),static_type(o.get('else'))
        return b if a=='never' else a if b in('never',a) else None
    return None
def is_function(o):
    """a function value, or a reference to a function; a lambda converted to a fun interface is a newSam instead"""
    return isinstance(o,dict) and (o.get('k') in('newDelegate','newClosure','newSuspendLambda') or isinstance(o.get('sty'),dict) and o['sty'].get('t')=='fn')
def is_fun_interface(t):
    """a named type that a function value cannot have otherwise"""
    n=tname(t)
    if n in(None,'nullable None'): return False
    n=n.replace('nullable ','')
    return not n.startswith(('kotlin.','System.','java.')) and '$' not in n
field_types={}
def collect_fields(o):
    if isinstance(o,dict):
        if o.get('sourceFieldId') and 'type' in o: field_types[o['sourceFieldId']]=o['type']
        for v in o.values(): collect_fields(v)
    elif isinstance(o,list):
        for v in o: collect_fields(v)
def returned(o):
    """the values returned by a function body, without those of the functions inside it"""
    if isinstance(o,list):
        for v in o: yield from returned(v)
    elif isinstance(o,dict) and not ('body' in o and 'params' in o):
        if o.get('k')=='return': yield o.get('value')
        for v in o.values(): yield from returned(v)
substring_bindings=set()
def is_substring(o): return isinstance(o,dict) and (o.get('method')=='substring' and len(o.get('args',[]))==2 or o.get('k')=='bindRef' and o.get('id') in substring_bindings)
def patterns(o,cur):
    if isinstance(o,list):
        for v in o:
            cur=span(v,cur) if isinstance(v,dict) else cur
            patterns(v,cur)
        return
    if not isinstance(o,dict): return
    cur=span(o,cur); k=o.get('k'); at=(str(cur[0]),cur[1])
    for b in o.get('bindings') or []:
        if isinstance(b,dict) and is_substring(b.get('expr')): substring_bindings.add(b.get('id'))
    if k=='irOperation':
        for a in o.get('args',[]):
            if isinstance(a,dict) and a.get('k')=='primitiveOperation' and a.get('op') in('plus','minus','times','div','rem') \
               and a.get('ownerType')!=a.get('ret') and tname(a.get('ownerType')) not in('kotlin.Byte','kotlin.Short','kotlin.Char'):
                bad.add((*at,'mixed',tname(a['ownerType']),a['op'],'->',tname(a['ret'])))
    if k=='cond' and isinstance(o.get('cond'),dict) and o['cond'].get('k')=='nullableHasValue' and isinstance(o.get('then'),dict) and o['then'].get('k')=='nullableValue':
        p,e=static_type(o['then']),static_type(o.get('else'))
        if p in PRIMITIVES and e not in(p,'never'): (bad if e else look).add((*at,'elvis',p,'?:',str(e)))
    if isinstance(o.get('sig'),list) and isinstance(o.get('args'),list):
        for t,a in zip(o['sig'],o['args']):
            if is_function(a) and is_fun_interface(t): bad.add((*at,'sam',str(o.get('method')),str(tname(t))))
            if tname(t) in('kotlin.CharSequence','nullable kotlin.CharSequence') and is_substring(a): bad.add((*at,'substring',str(o.get('method'))))
    if k=='var' and is_function(o.get('init')) and is_fun_interface(o.get('type')): bad.add((*at,'sam','value',str(tname(o['type']))))
    if k in('setField','setStaticField') and is_function(o.get('value')) and is_fun_interface(field_types.get(o.get('sourceFieldId'))):
        bad.add((*at,'sam','field '+str(o.get('name')),str(tname(field_types[o['sourceFieldId']]))))
    if 'body' in o and 'params' in o and is_fun_interface(o.get('ret')) and any(is_function(v) for v in returned(o['body'])):
        bad.add((*at,'sam','returned by '+str(o.get('name')),str(tname(o['ret']))))
    for b in o.get('bindings') or []:
        if isinstance(b,dict) and is_function(b.get('expr')) and is_fun_interface(b.get('type')): bad.add((*at,'sam','inlined',str(tname(b['type']))))
        if isinstance(b,dict) and tname(b.get('type'))=='kotlin.CharSequence' and is_substring(b.get('expr')): bad.add((*at,'substring','inlined'))
    for v in o.values(): patterns(v,cur)

# ---- reading BIR
MAGIC=b'DOTKT\0BIR\0MSGPACK+DEFLATE\0'
def unpack(b):
    p=0
    def take(n):
        nonlocal p
        p+=n; return b[p-n:p]
    def num(f,n): return struct.unpack('>'+f,take(n))[0]
    def one():
        c=take(1)[0]
        if c<0x80: return c
        if c<0x90: return {one():one() for _ in range(c&15)}
        if c<0xa0: return [one() for _ in range(c&15)]
        if c<0xc0: return take(c&31).decode()
        if c>=0xe0: return c-256
        if c==0xc0: return None
        if c in(0xc2,0xc3): return c==0xc3
        if c in(0xc4,0xc5,0xc6): return take(num('BHI'[c-0xc4],1<<c-0xc4))
        if c==0xca: return num('f',4)
        if c==0xcb: return num('d',8)
        if 0xcc<=c<=0xcf: return num('BHIQ'[c-0xcc],1<<c-0xcc)
        if 0xd0<=c<=0xd3: return num('bhiq'[c-0xd0],1<<c-0xd0)
        if c in(0xd9,0xda,0xdb): return take(num('BHI'[c-0xd9],1<<c-0xd9)).decode()
        if c in(0xdc,0xdd): return [one() for _ in range(num('HI'[c-0xdc],2<<c-0xdc))]
        if c in(0xde,0xdf): return {one():one() for _ in range(num('HI'[c-0xde],2<<c-0xde))}
        raise ValueError(hex(c))
    return one()

def metadata(b):
    """the tables of a .NET assembly: rows, start, width, streams, heap index sizes, number reader, coded index size"""
    u=struct.unpack_from; pe=u('<I',b,60)[0]; opt=pe+24; dirs=opt+(96 if u('<H',b,opt)[0]==0x10b else 112)
    sections=[u('<IIII',b,opt+u('<H',b,pe+20)[0]+40*i+8) for i in range(u('<H',b,pe+6)[0])]
    at=lambda rva: next(rva-va+raw for size,va,rawsize,raw in sections if va<=rva<va+max(size,rawsize))
    root=at(u('<I',b,at(u('<I',b,dirs+112)[0])+8)[0]); p=root+16+u('<I',b,root+12)[0]; streams={}
    count=u('<H',b,p+2)[0]; p+=4
    for _ in range(count):
        e=b.index(b'\0',p+8); streams[b[p+8:e].decode()]=root+u('<I',b,p)[0]; p+=8+(e-p-8)//4*4+4
    t=streams['#~']; heaps=b[t+6]; valid=u('<Q',b,t+8)[0]; rows={}; q=t+24
    for i in range(64):
        if valid>>i&1: rows[i]=u('<I',b,q)[0]; q+=4
    s,g,bl=(4 if heaps&f else 2 for f in(1,2,4))
    coded=lambda bits,*ts: 4 if max(rows.get(x,0) for x in ts)>=1<<16-bits else 2
    ix=lambda x: coded(0,x)
    extends=coded(2,2,1,27); parent=coded(5,6,4,1,2,8,9,10,0,14,23,20,17,26,27,32,35,38,39,40,42,44,43)
    width=[2+s+3*g,coded(2,0,26,35,1)+2*s,4+2*s+extends+ix(4)+ix(6),ix(4),2+s+bl,ix(6),8+s+bl+ix(8),ix(8),4+s,ix(2)+extends,
           coded(3,2,1,26,6,27)+s+bl,2+coded(2,4,8,23)+bl,parent+coded(3,6,10)+bl,coded(1,4,8)+bl,2+coded(2,2,6,32)+bl,6+ix(2),
           4+ix(4),bl,ix(2)+ix(20),ix(20),2+s+extends,ix(2)+ix(23),ix(23),2+s+bl,2+ix(6)+coded(1,20,23),ix(2)+2*coded(1,6,10),s,bl,
           2+coded(1,4,6)+s+ix(26),4+ix(4),8,4,16+bl+2*s,4,12,12+2*bl+2*s,4+ix(35),12+ix(35),4+s+bl,8+2*s+coded(2,38,35,39),
           8+s+coded(2,38,35,39),2*ix(2)]
    start=[]
    for i,w in enumerate(width): start.append(q); q+=w*rows.get(i,0)
    num=lambda o,w: u('<I' if w==4 else '<H',b,o)[0]
    return rows,start,width,streams,(s,g,bl),num,coded
def type_kinds(path):
    """{full name: is it an enum or a struct} of the types in an assembly"""
    b=open(path,'rb').read(); rows,start,width,streams,(s,g,bl),num,coded=metadata(b)
    def text(o): o=streams['#Strings']+num(o,s); return b[o:b.index(b'\0',o)].decode()
    ext,res,ix=coded(2,2,1,27),coded(2,0,26,35,1),coded(0,2); names={}; value={}; outer={}
    for i in range(rows.get(41,0)): o=start[41]+i*width[41]; outer[num(o,ix)]=num(o+ix,ix)
    for i in range(1,rows.get(2,0)+1):
        o=start[2]+(i-1)*width[2]; names[i]=(text(o+4+s),re.sub(r'`\d+$','',text(o+4))); e=num(o+4+2*s,ext); x=start[1]+((e>>2)-1)*width[1]+res
        value[i]=e&3==1 and (text(x+s),text(x)) in(('System','Enum'),('System','ValueType'))
    def full(i): ns,n=names[i]; return full(outer[i])+'.'+n if i in outer else ns+'.'+n if ns else n
    return {full(i):value[i] for i in names}
def inline_payloads(path,id_only=False):
    """{declaration id: (method name, payload)} of the inline functions in a DotKt assembly, or only its module id"""
    b=open(path,'rb').read(); u=struct.unpack_from
    if b'bir-msgpack' not in b: return None if id_only else {}
    rows,start,width,streams,(s,g,bl),num,coded=metadata(b); parent=coded(5,6,4,1,2,8,9,10,0,14,23,20,17,26,27,32,35,38,39,40,42,44,43)
    module=uuid.UUID(bytes_le=b[(m:=streams['#GUID']+16*(num(start[0]+2+s,g)-1)):m+16]).hex; out={}
    if id_only: return module
    for o in range(start[12],start[12]+width[12]*rows.get(12,0),width[12]):
        owner=num(o,parent)
        if owner&31: continue                      # not on a method
        x=streams['#Blob']+num(o+width[12]-bl,bl); c=b[x]
        size,x=(c,x+1) if c<128 else ((c&63)<<8|b[x+1],x+2) if c<192 else ((c&31)<<24|b[x+1]<<16|b[x+2]<<8|b[x+3],x+4)
        v=b[x:x+size]; m=re.match(rb'\x01\x00(....)[\x0d\x15]bir-msgpack(\+deflate)?/1(....)',v,re.S)
        if not m: continue                         # not KotlinBodyAttribute(int, codec, bytes)
        d=v[m.end():m.end()+u('<I',m[3])[0]]
        n=streams['#Strings']+num(start[6]+((owner>>5)-1)*width[6]+8,s)
        out[f'{module}:{0x06000000|owner>>5:08X}']=(b[n:b.index(b'\0',n)].decode(),zlib.decompress(d,-15) if m[2] else d)
    return out

# ---- moved: a model of what bir2cir does with suspend functions (SuspendColdLowering) after it has expanded the inlines
ESCAPES={'return':'return','returnExpr':'return','throw':'throw','throwExpr':'throw','goto':'jump','break':'break','continue':'continue'}
FRAMES={'newClosure','newDelegate','newSam','inlineLambda','newSuspendLambda','localFun'}
CALLS={'callStatic','callInstance','callLocal','constrainedCall','genericStatic','genericInstance','nativeStatic','nativeInstance','functionInvoke','delegateInvoke','new','newClr'}
class Env:
    """what an inlined body sees: its lambda arguments, and whether its `return` is a jump to the end of the inlined code"""
    def __init__(self,lambdas=None,tail=None,inlined=False,routed=False): self.lambdas,self.tail,self.inlined,self.routed=lambdas or {},tail,inlined,routed
TOP=Env(); keep=[]; own={}; imported={}; module_files={}; unknown=set(); moved=set(); reordered=set()
def raw_has(o,kinds):
    if isinstance(o,list): return any(raw_has(v,kinds) for v in o)
    return isinstance(o,dict) and (o.get('k') in kinds or any(raw_has(v,kinds) for v in o.values() if isinstance(v,(dict,list))))
def own_return(o):
    if isinstance(o,list): return any(own_return(v) for v in o)
    if not isinstance(o,dict) or o.get('k') in FRAMES-{'inlineLambda'}: return False
    return o.get('k') in('return','returnExpr') or any(own_return(v) for v in o.values() if isinstance(v,(dict,list)))
def payload(call):
    """parameters and body of the inline function that is called"""
    i=call.get('declarationId')
    if isinstance(i,bytes): i=f"{call.get('_module')}:{int.from_bytes(i,'little'):08X}"
    if i in own: return own[i]
    m=str(i).split(':')[0]
    if m in module_files:
        for t,(n,d) in inline_payloads(module_files.pop(m)).items(): imported[t]=d
    p=imported.get(i)
    if isinstance(p,bytes): p=imported[i]=stamp(unpack(p),m)
    return p if p and p.get('body') is not None else None
def stamp(o,module):
    """declaration ids in a payload are relative to its assembly"""
    if isinstance(o,dict):
        if o.get('k')=='callInline': o['_module']=module
        for v in o.values(): stamp(v,module)
    elif isinstance(o,list):
        for v in o: stamp(v,module)
    return o
expansions={}
def expand(o,env):
    """(kind, [(role, child, env)]) of a node as bir2cir sees it after expanding inline calls"""
    key=(id(o),id(env))
    if key not in expansions: expansions[key]=_expand(o,env)
    return expansions[key]
def _expand(o,env):
    k=o.get('k')
    if k=='callEval':
        return 'valueBlock',[('stmt',b.get('expr'),env) for b in o.get('bindings') or []]+[('result',o.get('expr'),env)]
    if k=='callInline':
        p=payload(o); args=o.get('args') or []; parts=[]
        for r in(o.get('recvs') or {}).values():
            if isinstance(r,dict) and 'k' in r: parts.append(('stmt',r,env))
        if p is None: unknown.add(str(o.get('callee')))
        params=(p or {}).get('params') or []; first=max(len(params)-len(args),0); lambdas={}
        for i,a in enumerate(args):
            if not isinstance(a,dict): continue
            inner=(a,env) if a.get('k')=='inlineLambda' else env.lambdas.get(a.get('name')) if a.get('k')=='local' else None
            if inner is None: parts.append(('stmt',a,env))
            elif p is None: parts+=[('stmt',inner[0].get('body'),inner[1]),('result',inner[0].get('result'),inner[1])]
            elif first+i<len(params): lambdas[params[first+i].get('name')]=inner
        if p is None: return 'valueBlock',parts
        body=[s for s in p['body'] if not(isinstance(s,dict) and s.get('k')=='sourcePoint')]
        last=body[-1] if body and isinstance(body[-1],dict) and body[-1].get('k')=='return' else None
        early=own_return([s for s in body if s is not last]) or last is not None and own_return(last.get('value'))
        inner=Env(lambdas,None if early else last,True,True); keep.append(inner)
        return 'valueBlock',parts+[('stmt',body,inner)]
    if k=='functionInvoke' and isinstance(o.get('recv'),dict) and o['recv'].get('k')=='local' and o['recv'].get('name') in env.lambdas:
        f,inner=env.lambdas[o['recv']['name']]
        return 'valueBlock',[('stmt',a,env) for a in o.get('args') or []]+[('stmt',f.get('body'),inner),('result',f.get('result'),inner)]
    if k=='forIn':
        t=tname(o.get('srcType')); s=o.get('src') or {}
        if t=='kotlin.ranges.IntRange' or t=='kotlin.ranges.IntProgression' and s.get('k')=='callStatic' and s.get('method')=='downTo':
            return 'for',[('header',s,env),('body',o.get('body'),env)]
        if o.get('fallback'): return 'block',[('stmt',o['fallback'],env)]
    if k=='forArray': return 'for',[('header',o.get('array'),env),('body',o.get('body'),env)]
    if k in('return','returnExpr') and env.routed: k='exprStmt' if o is env.tail else 'goto'
    if k=='try':
        return k,[('body',o.get('body'),env)]+[('catch',c.get('body'),env) for c in o.get('catches') or []]+[('finally',o.get('finally'),env)]
    return k,[(a,v,env) for a,v in o.items() if isinstance(v,(dict,list)) and a not in('target','sty','type','srcType','sig','typeArgs','invokedType','sourceLocal')]
def never(o,k):
    """a value of type Nothing, such as `error("..")`, which bir2cir turns into a throw where something consumes it"""
    return k=='irOperation' and o.get('op')=='noWhenBranchMatchedException' or k=='callInline' and tname(o.get('retType'))=='kotlin.Nothing' or \
        k is not None and any(tname(o.get(a))=='kotlin.Nothing' for a in('sty','ret','dynRet'))
memo={}
def holds(what,o,env):
    """does the code contain `esc`: a jump out, `own`: a suspension, `any`: a suspension, also inside lambdas"""
    if isinstance(o,list): return any(holds(what,v,env) for v in o)
    if not isinstance(o,dict): return False
    key=(what,id(o),id(env))
    if key not in memo: memo[key]=False; memo[key]=_holds(what,o,env)
    return memo[key]
def _holds(what,o,env):
    k,parts=expand(o,env)
    if what=='esc':
        if k in ESCAPES or never(o,o.get('k')): return True
        if k in('exprStmt','throw'):                                    # a call in statement position stays as it is
            e=o.get('expr') or o.get('value')
            if isinstance(e,dict) and e.get('k') in CALLS: return any(holds(what,v,x) for _,v,x in expand(e,env)[1])
    elif o.get('suspendCall') or k=='functionInvoke' and (o.get('invokedType') or {}).get('suspend'): return True
    return (k not in FRAMES or what=='any' and k!='localFun') and any(holds(what,v,e) for _,v,e in parts)
def reasons(o,env,acc):
    if isinstance(o,list):
        for v in o: reasons(v,env,acc)
    elif isinstance(o,dict):
        k,parts=expand(o,env)
        if k in ESCAPES: acc.add(ESCAPES[k])
        elif never(o,o.get('k')) and not k=='exprStmt': acc.add('throw')
        if k not in FRAMES:
            for _,v,e in parts: reasons(v,e,acc)
    return acc
class Machine:
    """one suspend function or lambda; `whole` is the loop or try whose code is rewritten in place"""
    def __init__(self,fn,at): self.fn,self.at,self.whole,self.lifts=fn,at,[],0
    def lift(self,o,env):
        self.lifts+=1
        if self.whole: moved.add((*self.at,'moved','+'.join(sorted(reasons(o,env,set()))),'out of '+self.whole[0],'in '+self.fn))
    def stmt(self,o,env):
        if isinstance(o,list):
            for v in o: self.stmt(v,env)
            return
        if not isinstance(o,dict): return
        self.point(o,env); k,parts=expand(o,env)
        if k=='try':
            if holds('own',o.get('body'),env):
                for _,v,e in parts: self.stmt(v,e)
            else: plain([v for _,v,_ in parts],env,self.fn,self.at)     # nothing is moved out of a try that does not suspend
        elif k=='block':
            for _,v,e in parts: self.stmt(v,e)
        else: self.expr(o,env)
    def point(self,o,env):
        s=o.get('span')
        if o.get('k')=='sourcePoint' and isinstance(s,dict) and s.get('f') and not env.inlined: self.at=(str(s['f']),s.get('l'))
    def expr(self,o,env):
        """returns whether evaluating what is left of the expression in place has an effect"""
        if isinstance(o,list): return any([self.expr(v,env) for v in o])
        if not isinstance(o,dict): return False
        self.point(o,env); k,parts=expand(o,env)
        if k in FRAMES:
            plain(o,env,self.fn,self.at); return False
        if k in('valueBlock','cond') and (holds('esc',o,env) or holds('own',o,env)):
            self.lift(o,env); effect=False
            for role,v,e in parts:
                if role=='result': effect=self.expr(v,e)
                elif role in('stmt','stmts'): self.stmt(v,e)
                else: self.expr(v,e)
            return effect and k!='cond'
        if k=='for' and holds('own',o,env):                              # becomes labels and jumps, so its body is handled like other code
            for role,v,e in parts: self.stmt(v,e) if role=='body' else self.expr(v,e)
            return False
        operands=[(r,x,e) for r,v,e in parts for x in(v if isinstance(v,list) else [v])]
        suspending=max([i for i,(_,v,e) in enumerate(operands) if holds('own',v,e)],default=-1); earlier=False
        for i,(role,v,e) in enumerate(operands):
            inside=k=='try' or k=='for' and role=='body' or k in('while','doWhile')
            if inside: self.whole.append(k)
            before=self.lifts; effect=self.expr(v,e)
            if inside: self.whole.pop()
            elif self.lifts>before and earlier and k in ORDERED:
                reordered.add((*self.at,'order',str(o.get('method') or o.get('op') or k),'in '+self.fn))
            if effect and i>=suspending: earlier=True
        return earlier or k in CALLS and not o.get('suspendCall')
ORDERED=CALLS|{'primitiveOperation','irOperation','concat','objEq','arrayGet','arraySet','newArray','setField','fieldSetExpr','propertySet','objectMethod','spreadConcat','binop','setStaticField'}
def plain(o,env,fn,at):
    """ordinary code: only the suspend lambdas in it matter"""
    if isinstance(o,list):
        for v in o:
            if isinstance(v,dict) and v.get('k')=='sourcePoint' and isinstance(v.get('span'),dict) and v['span'].get('f') and not env.inlined:
                at=(str(v['span']['f']),v['span'].get('l'))
            plain(v,env,fn,at)
        return
    if not isinstance(o,dict): return
    k=o.get('k')
    if k=='newSuspendLambda':
        inner=Env(env.lambdas,None,env.inlined); keep.append(inner)
        for a,v in o.items():
            if a not in('body',): plain(v,env,fn,at)
        Machine('a suspend lambda of '+fn.removeprefix('a suspend lambda of '),at).stmt(o.get('body'),inner); return
    if k=='localFun' and isinstance(o.get('decl'),dict): function(o['decl'],f"{o['decl'].get('sourceName')} in {fn}",env,at); return
    if k=='callInline':
        p=payload(o); id_=id(p)
        if p is not None and with_lambda.setdefault(id_,raw_has(p['body'],{'newSuspendLambda','callInline'})):
            if (id_,id(env),id(o)) in visited: return
            visited.add((id_,id(env),id(o)))
            for _,v,e in expand(o,env)[1]: plain(v,e,fn,at)
            return
    if k=='functionInvoke' and expand(o,env)[0]=='valueBlock' :
        for _,v,e in expand(o,env)[1]: plain(v,e,fn,at)
        return
    if k=='forIn': o={a:v for a,v in o.items() if a!='fallback'}; keep.append(o)
    for v in o.values():
        if isinstance(v,(dict,list)): plain(v,env,fn,at)
with_lambda={}; visited=set()
local_functions={}
def index_locals(o):
    """the captured variables that each local function gets by reference and writes, also through another local function"""
    calls={}; written={}; order={}
    def visit(o,ids):
        if isinstance(o,list):
            for v in o: visit(v,ids)
        elif isinstance(o,dict):
            k=o.get('k')
            if k=='localFun' and isinstance(o.get('decl'),dict):
                d=o['decl']; i=o['id']; local_functions[i]=d; written[i]=set(); calls[i]=[]; ids=ids+[i]
                order[i]=[p.get('name') if p.get('sharedCellType') and p['sharedCellType']!=p.get('type') else None for p in d.get('params') or []]
            elif k in('setLocal','byRefStore'):
                for i in ids: written[i]|={o.get('name')}&set(order[i])
            elif k=='callLocal' and ids: calls[ids[-1]].append(o)
            for v in o.values():
                if isinstance(v,(dict,list)): visit(v,ids)
    visit(o,[]); changed=True
    while changed:
        changed=False
        for i,cs in calls.items():
            for c in cs:
                for p,a in zip(order.get(c.get('id'),[]),c.get('args') or []):
                    if p in written.get(c.get('id'),()) and isinstance(a,dict) and a.get('name') in order[i] and a.get('name') not in written[i]:
                        written[i].add(a['name']); changed=True
    for i,d in local_functions.items(): d['_written']=sorted(filter(None,written.get(i,())))
def scan_lost(o,cur):
    if isinstance(o,list):
        for v in o:
            cur=span(v,cur) if isinstance(v,dict) else cur
            scan_lost(v,cur)
    elif isinstance(o,dict):
        cur=span(o,cur)
        if o.get('k')=='callLocal' and (d:=local_functions.get(o.get('id'))) and d['_written'] and holds('own',[o.get('recv'),o.get('args')],TOP):
            bad.add((str(cur[0]),cur[1],'lost',str(d.get('sourceName')),'writes',','.join(n.removeprefix('cap$') for n in d['_written'])))
        for v in o.values():
            if isinstance(v,(dict,list)): scan_lost(v,cur)
def functions(o,owner=''):
    if isinstance(o,list):
        for v in o: yield from functions(v,owner)
    elif isinstance(o,dict):
        if isinstance(o.get('body'),list) and 'params' in o and 'k' not in o: yield owner+str(o.get('name') or 'constructor'),o; return
        owner=o['name'].rsplit('.',1)[-1]+'.' if 'kind' in o and isinstance(o.get('name'),str) else owner
        for v in o.values():
            if isinstance(v,(dict,list)): yield from functions(v,owner)
def function(m,fn,env,at):
    if (m.get('mods') or {}).get('suspend') and holds('any',m.get('body'),env): Machine(fn,at).stmt(m.get('body'),env)
    else: plain(m.get('body'),env,fn,at)
def scan_moved(name,d):
    for fn,m in functions(d):
        at=str((m.get('pos') or {}).get('f') or name),(m.get('pos') or {}).get('l') or 0
        function(m,fn,TOP,at); plain([v for a,v in m.items() if a!='body'],TOP,fn,at)
    expansions.clear(); memo.clear(); keep.clear(); visited.clear()
def index_inlines(d):
    for _,m in functions(d):
        if (m.get('mods') or {}).get('inline') and m.get('declarationId'): own[m['declarationId']]=m

# ---- identity
own_types={}; own_methods={}; assemblies=[]; imported_types={}; params={'method':[],'type':[]}; found_inside={}
def index_types(o):
    if isinstance(o,list):
        for v in o: index_types(v)
    elif isinstance(o,dict):
        if 'kind' in o and isinstance(o.get('name'),str) and 'k' not in o and 't' not in o:
            own_types[o['name']]=o['kind']=='enum' or any(isinstance(f,dict) and f.get('valueClassStorage') for f in o.get('fields') or [])
        if 'params' in o and 'body' in o and o.get('declarationId'): own_methods[o['declarationId']]=o
        for v in o.values():
            if isinstance(v,(dict,list)): index_types(v)
def is_value(n):
    """True: a .NET enum or a number, False: an object, None: not known"""
    if n in PRIMITIVES: return True
    if n in own_types: return own_types[n]
    if n.startswith('System.') and n!='System.Object': return None
    while assemblies and n not in imported_types: imported_types.update(type_kinds(assemblies.pop()))
    return imported_types.get(n,False if n.startswith('kotlin.') else None)
ANY={'kotlin.Any','System.Object','kotlin.Comparable','kotlin.Enum','kotlin.Number','kotlin.io.Serializable','java.io.Serializable'}
def operand_type(o):
    """the type of an operand as BIR writes it, None if the BIR does not say"""
    if not isinstance(o,dict): return None
    k=o.get('k')
    if k=='isInstRef' and isinstance(o.get('type'),dict): return {'t':'nullable','of':o['type']}
    for a in('sty','type'):
        if isinstance(o.get(a),dict): return o[a]
    if k in('valueBlock','callEval'): return operand_type(o.get('result') or o.get('expr'))
    if k=='cond':
        for a in('then','else'):
            if static_type(o.get(a))!='never' and (t:=operand_type(o.get(a))): return t
    if k in('this','companionValue','staticInstance','objectInstance'): return {'t':'fn'}
    if k=='arrayGet' and (t:=operand_type(o.get('array'))): return t.get('elem') or (t.get('args') or [None])[0]
    for a in('dynRet','ret'):
        if isinstance(o.get(a),dict): return o[a]
    n=static_type(o)
    return {'t':'fqn','name':n} if n and n!='never' and 'nullable' not in n else None
def put(t,args):
    """the type with the type arguments of a call in place of the type parameters"""
    if isinstance(t,list): return [put(v,args) for v in t]
    if not isinstance(t,dict): return t
    if t.get('t')=='tv' and t.get('scope')=='method' and args and t.get('i',0)<len(args): return args[t['i']]
    if t.get('t')=='nullable':
        of=put(t.get('of'),args); return of if isinstance(of,dict) and of.get('t')=='nullable' else {**t,'of':of}
    return {a:put(v,args) if isinstance(v,(dict,list)) else v for a,v in t.items()}
def arguments(m,args):
    """the type arguments as the code of an imported function numbers them: `$storage1` stands for the second one again"""
    extra=[re.fullmatch(r'\$storage(\d+)',str(p.get('name'))) for p in (m.get('typeParams') or [])[len(args):]]
    return args+[args[int(e[1])] if e and int(e[1])<len(args) else None for e in extra]
def kind(t):
    """(nullable, 'null' | 'value' | 'generic' | 'any' | 'object' | None, name)"""
    if not isinstance(t,dict): return False,None,'?'
    if t.get('t')=='nullable': _,c,n=kind(t.get('of')); return True,'null' if n=='kotlin.Nothing' else c,n
    if t.get('t')=='tv':
        ps=params.get(t.get('scope')) or params['type']; p=ps[t['i']] if t.get('i',0)<len(ps) else {}
        bounds=[kind(c) for c in p.get('constraints') or []]
        return False,'object' if any(c=='object' for _,c,_ in bounds) else 'generic',str(p.get('name') or 'T')
    if t.get('t')!='fqn': return False,'object',str(t.get('t'))
    n=re.sub(r'`\d+','',t['name']).replace('+','.'); v=n not in ANY and is_value(n)
    return False,'any' if n in ANY else 'value' if v else 'object' if v is False else None,n
def identity(o,args=None):
    """what is wrong with an identity comparison: (certain, text), or None"""
    ops=o.get('args') or []
    if len(ops)!=2 or any(isinstance(a,dict) and a.get('k')=='const' and a.get('value') is None for a in ops): return None
    types=[operand_type(v) for v in ops]; (na,a,x),(nb,b,y)=[kind(put(t,args)) for t in types]
    if 'null' in(a,b) or 'kotlin.Nothing' in(x,y): return None
    text=f"{x}{'?'*na} === {y}{'?'*nb}"
    if na and a=='value' or nb and b=='value': return True,text
    if args and a==b=='value' and any(isinstance(t,dict) and t.get('t')=='tv' for t in types): return x not in PRIMITIVES,text
    if 'value' in(a,b) and (a in('any','generic') or b in('any','generic')): return (y if b=='value' else x) not in PRIMITIVES,text
    if None in(a,b): return False,text+' (type not known)'
    return (False,text) if 'generic' in(a,b) and 'object' not in(a,b) else None
def exchange(o,args=None):
    """a compareAndSet on an atomic reference to a value that is boxed anew for each call, so that it never succeeds"""
    if str(o.get('method')) not in('compareAndSet','compareAndExchange','weakCompareAndSet') or not isinstance(o.get('target'),dict): return None
    t=put(o['target'].get('ownerType') or {},args); n=str(t.get('name')).split('`')[0].rsplit('.',1)[-1]
    if n not in('AtomicReference','AtomicRef','WorkaroundAtomicReference') or not t.get('args'): return None
    null,k,x=kind(t['args'][0]); return f"{o['method']} on {n}<{x}{'?'*null}>" if k=='value' else None
def method_of(o):
    """the function that a call with type arguments runs, if its code is at hand"""
    if o.get('k')=='callInline': return payload(o)
    i=(o.get('target') or {}).get('declarationId') if isinstance(o.get('target'),dict) else None
    return own_methods.get(i)
def inside(m,args,foreign):
    """identity comparisons in a called function that are wrong for these type arguments"""
    key=(id(m),json.dumps(args,sort_keys=True,default=str))
    if key in found_inside: return found_inside[key]
    found_inside[key]=out=set()
    def visit(o,generic):
        if isinstance(o,list):
            for v in o: visit(v,generic)
        elif isinstance(o,dict):
            if o.get('k')=='irOperation' and o.get('op')=='EQEQEQ':
                h=identity(o,args)
                if h and h[0] and (foreign or not (identity(o) or [False])[0]): out.add(h[1])
            if (h:=exchange(o,args)) and (foreign or not exchange(o)): out.add(h)
            if o.get('typeArgs') and (n:=method_of(o)) or foreign and o.get('k')=='callInline' and (n:=payload(o)):
                out.update(inside(n,arguments(n,put(o.get('typeArgs') or [],args)),foreign))
            for a,v in o.items():
                if isinstance(v,(dict,list)) and a not in('sty','type','sig','ret'): visit(v,generic)
    visit(m.get('body'),False); return out
def scan_identity(o,cur):
    if isinstance(o,list):
        for v in o:
            cur=span(v,cur) if isinstance(v,dict) else cur
            scan_identity(v,cur)
        return
    if not isinstance(o,dict): return
    cur=span(o,cur); at=(str(cur[0]),cur[1]); k=o.get('k'); before=dict(params)
    if isinstance(o.get('typeParams'),list): params['method' if 'params' in o else 'type']=o['typeParams']
    if k=='irOperation' and o.get('op')=='EQEQEQ' and (h:=identity(o)): (bad if h[0] else look).add((*at,'identity',h[1]))
    if h:=exchange(o): bad.add((*at,'identity',h))
    foreign=k=='callInline' and o.get('declarationId') not in own
    if (o.get('typeArgs') or foreign) and (m:=method_of(o)):
        for h in inside(m,arguments(m,o.get('typeArgs') or []),foreign): bad.add((*at,'identity',h,'in '+str(o.get('callee') or o.get('method'))))
    for v in o.values():
        if isinstance(v,(dict,list)): scan_identity(v,cur)
    params.update(before)

def place_lambdas(d):
    """gives the lifted functions of lambdas, which have no position, the position where the lambda is"""
    lifted={m['declarationId']:m for _,m in functions(d) if m.get('declarationId') and not m.get('pos')}; todo=[]
    def visit(o,cur):
        if isinstance(o,list):
            for v in o:
                cur=span(v,cur) if isinstance(v,dict) else cur
                visit(v,cur)
        elif isinstance(o,dict):
            cur=span(o,cur)
            for a,v in o.items():
                if isinstance(v,(dict,list)): visit(v,cur)
                elif cur and isinstance(v,str) and v in lifted and lifted[v] is not o:
                    m=lifted.pop(v); m['pos']={'f':cur[0],'l':cur[1]}; todo.append(m)
    for _,m in list(functions(d)):
        if m.get('pos'): visit(m,None)
    while todo and lifted: visit(todo.pop(),None)
def references(folder):
    """the DotKt assemblies the build used, by module id"""
    for rsp in(folder/'dotkt-bir2cir.rsp',folder.parent/'dotkt-bir2cir.rsp'):
        if not rsp.is_file(): continue
        for path in re.split(r'["\n;]',rsp.read_text()):
            if path.endswith('.dll') and 'Microsoft.NETCore.App' not in path and path not in read:
                read.add(path)
                if pathlib.Path(path).is_file() and (m:=inline_payloads(path,True)): module_files[m]=path; assemblies.append(path)
                elif not pathlib.Path(path).is_file(): missing.add(path)
read=set(); missing=set()
def load(f):
    b=f.read_bytes()
    return unpack(zlib.decompress(b[len(MAGIC)+4:],-15)) if b.startswith(MAGIC) else json.loads(b)
def scan(files):
    """one project: its findings, and the inline functions that could not be read"""
    result=[]
    def run():
        docs=[(f,load(f)) for f in files]
        references(files[0].parent)
        for _,d in docs: index_inlines(d); index_types(d); place_lambdas(d)
        for f,d in docs:
            walk(d,(f.name,0),None,None); substring_bindings.clear(); field_types.clear(); collect_fields(d); patterns(d,(f.name,0)); scan_identity(d,(f.name,0))
            local_functions.clear(); index_locals(d); scan_lost(d,(f.name,0)); scan_moved(f.name,d)
        for h in hits: (bad if h[2]=='direct' or not any('?' in x for x in h[3:5]) and 'withLock' not in str(h) else look).add((*h[:2],'try-loop',*h[3:]))
        bad.update(moved); look.update(reordered); result.append((bad,look,unknown))
    sys.setrecursionlimit(1<<20); threading.stack_size(256<<20); t=threading.Thread(target=run); t.start(); t.join()
    return result[0] if result else None
def main():
    newest={}
    for r in sys.argv[1:]:
        for f in sorted(pathlib.Path(r).resolve().rglob('*.bir.*')):
            if f.suffix in('.json','.msgpack'):
                k=str(f)[:-len(f.suffix)]
                if k not in newest or f.stat().st_mtime>newest[k].stat().st_mtime: newest[k]=f
    if not newest: print('no BIR found: build first, then pass the obj directories',file=sys.stderr); return 2
    projects={}
    for f in newest.values(): projects.setdefault(f.parent,[]).append(f)
    with multiprocessing.Pool(min(4,len(projects)),maxtasksperchild=1) as pool: results=pool.map(scan,projects.values(),chunksize=1)
    failed=[str(p) for p,r in zip(projects,results) if r is None]; lines={}
    for r in filter(None,results):
        for n,g in(('BAD',r[0]),('look',r[1])):
            for h in g: lines.setdefault(n,set()).add(' '.join([n,f'{h[0]}:{h[1]}',*map(str,h[2:])]))
    for n in('BAD','look'):
        for l in sorted(lines.get(n,())): print(l)
    unread=sorted(set().union(*(r[2] for r in results if r)))
    for p in failed: print('NOT SCANNED (see the error above; is a build running?)',p)
    if unread: print('NOT COMPLETE, inline functions not found (an assembly was rebuilt after the project that uses it: build again):',', '.join(unread))
    print(f'{len(projects)} projects, {len(newest)} files, {len(lines.get("BAD",()))} to rewrite, {len(lines.get("look",()))} to look at')
    return 2 if failed else 1 if lines.get('BAD') else 2 if unread else 0
if __name__=='__main__': sys.exit(main())
