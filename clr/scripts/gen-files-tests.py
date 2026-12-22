#!/usr/bin/env python3
"""Makes kotlinx-io's SmokeFileTest runnable without kotlin.test, which DotKt does not have.

Copies it from external/kotlinx-io to artifacts/files-tests with the asserts of tests/files-smoke/Asserts.kt, and adds
runUpstreamTests(), which calls every @Test function.
"""
import pathlib, re
clr = pathlib.Path(__file__).resolve().parent.parent
source = (clr / 'external/kotlinx-io/core/common/test/files/SmokeFileTest.kt').read_text()
names = re.findall(r'@Test\s+fun (\w+)\(\)', source)
assert len(names) > 25, names
# Segment.SIZE is internal.
source = re.sub(r'^\s*@(Test|AfterTest)\n', '', source.replace('import kotlin.test.*', 'import asserts.*').replace('Segment.SIZE', '8192'), flags=re.M)
source += '\nfun runUpstreamTests() {\n' + ''.join(f'    test("{n}") {{ val t = SmokeFileTest(); try {{ t.{n}() }} finally {{ t.cleanup() }} }}\n' for n in names) + '}\n'
out = clr / 'artifacts/files-tests/SmokeFileTest.kt'
out.parent.mkdir(parents=True, exist_ok=True)
if not out.exists() or out.read_text() != source: out.write_text(source)
