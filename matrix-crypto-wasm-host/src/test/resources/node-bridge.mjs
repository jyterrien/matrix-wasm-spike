// Pont de test : lit des lignes JSON {"op","req"} sur stdin, appelle le module Wasm, écrit la réponse JSON sur une ligne.
import { WASI } from 'node:wasi';
import { readFileSync } from 'node:fs';
import { createInterface } from 'node:readline';

const mod = await WebAssembly.compile(readFileSync(process.argv[2]));
const imports = WebAssembly.Module.imports(mod);
const wasi = new WASI({ version: 'preview1', args: [], env: {} });
const importObject = { ...wasi.getImportObject() };
if (imports.some(i => i.module === 'env' && i.name === 'memory'))   // variante « threads » : mémoire partagée importée
  importObject.env = { memory: new WebAssembly.Memory({ initial: 64, maximum: 16384, shared: true }) };
const inst = await WebAssembly.instantiate(mod, importObject);
wasi.initialize(inst);
const ex = inst.exports, enc = new TextEncoder(), dec = new TextDecoder();
const put = (s) => { const b = enc.encode(s); const p = ex.alloc(b.length); new Uint8Array(ex.memory.buffer, p, b.length).set(b); return [p, b.length]; };

for await (const line of createInterface({ input: process.stdin })) {
  const { op, req } = JSON.parse(line);
  const [po, lo] = put(op), [pr, lr] = put(req);
  const packed = BigInt.asUintN(64, ex.invoke(po, lo, pr, lr));
  const ptr = Number(packed >> 32n), len = Number(packed & 0xFFFFFFFFn);
  const out = dec.decode(new Uint8Array(ex.memory.buffer, ptr, len).slice());
  ex.dealloc(ptr, len); ex.dealloc(po, lo); ex.dealloc(pr, lr);
  process.stdout.write(out + '\n');
}
