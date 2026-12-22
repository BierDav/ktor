#!/usr/bin/env python3
"""Writes an rd.xml that keeps the collection interfaces' members: collection-roots.py <output>

For calls on star-projected collections, and in classes that delegate to one (`MutableSet<T> by set`), DotKt's
StarProjectionRuntime finds Contains, Count and the like by reflection on the interface. NativeAOT removes that metadata:
"Missing projected member Contains". Every value type needs an instantiation of its own; reference types share one.
"""
import sys
CORE = 'System.Private.CoreLib'
OBJECT = 'System.Object'
VALUES = ['System.' + n for n in ('Boolean', 'Char', 'SByte', 'Int16', 'Int32', 'Int64', 'Single', 'Double')]
ONE = ['IEnumerable', 'IEnumerator', 'IReadOnlyCollection', 'ICollection', 'IReadOnlyList', 'IList', 'IReadOnlySet', 'ISet']
TWO = ['IReadOnlyDictionary', 'IDictionary']
def of(name, *args): return f"System.Collections.Generic.{name}`{len(args)}[{','.join(f'[{a}, {CORE}]' for a in args)}]"
types = ['System.Collections.' + n for n in ('IEnumerable', 'IEnumerator', 'ICollection', 'IList', 'IDictionary', 'IDictionaryEnumerator')]
types += [of(n, t) for n in ONE for t in [OBJECT] + VALUES]
types += [of(n, k, v) for n in TWO for k in [OBJECT, 'System.Int32', 'System.Int64'] for v in [OBJECT] + VALUES]
lines = [f'      <Type Name="{t}" Dynamic="Required All" />' for t in types]
open(sys.argv[1], 'w').write('\n'.join(['<Directives>', '  <Application>', f'    <Assembly Name="{CORE}">', *lines,
                                          '    </Assembly>', '  </Application>', '</Directives>', '']))
