// Vérifie le module .wasm SANS la JVM (Node >= 20) : imports, exports, ABI, Megolm.
// Usage : node tools/check-wasm.mjs rust/target/wasm32-wasip1/release/crypto_wasm_spike.wasm
import { WASI } from 'node:wasi';
import { readFileSync } from 'node:fs';

const file = process.argv[2];
if (!file) { console.error('usage: node check-wasm.mjs <module.wasm>'); process.exit(2); }

const mod = await WebAssembly.compile(readFileSync(file));
const imports = WebAssembly.Module.imports(mod);
console.log('imports :', imports.map(i => `${i.module}.${i.name}`).join(', '));
console.log('exports :', WebAssembly.Module.exports(mod).map(e => e.name).join(', '));

// Tout import hors wasi_snapshot_preview1 (hors mémoire) trahit une dépendance à un hôte JS
// (ex. __wbindgen_*) : le module ne tournerait pas dans Chicory sans stubs.
const foreign = imports.filter(i => i.module !== 'wasi_snapshot_preview1' && !(i.module === 'env' && i.name === 'memory'));
if (foreign.length) { console.error('IMPORTS NON-WASI :', foreign); process.exit(1); }

const wasi = new WASI({ version: 'preview1', args: [], env: {} });
const importObject = { ...wasi.getImportObject() };
if (imports.some(i => i.module === 'env' && i.name === 'memory')) {
  // variante wasm32-wasip1-threads (mémoire partagée importée) : uniquement pour ce test hors JVM
  importObject.env = { memory: new WebAssembly.Memory({ initial: 18, maximum: 16384, shared: true }) };
  console.log('(variante threads détectée : mémoire partagée fournie)');
}
const inst = await WebAssembly.instantiate(mod, importObject);
wasi.initialize(inst);                       // appelle _initialize (module reactor)
const ex = inst.exports;
const enc = new TextEncoder(), dec = new TextDecoder();

const put = (s) => { const b = enc.encode(s); const p = ex.alloc(b.length); new Uint8Array(ex.memory.buffer, p, b.length).set(b); return [p, b.length]; };
function call(op, req = '{}') {
  const [po, lo] = put(op), [pr, lr] = put(req);
  const packed = BigInt.asUintN(64, ex.invoke(po, lo, pr, lr));
  const ptr = Number(packed >> 32n), len = Number(packed & 0xFFFFFFFFn);
  const out = JSON.parse(dec.decode(new Uint8Array(ex.memory.buffer, ptr, len).slice()));
  ex.dealloc(ptr, len); ex.dealloc(po, lo); ex.dealloc(pr, lr);
  return out;
}
const must = (c, m) => { if (!c) { console.error('ÉCHEC :', m); process.exit(1); } };

must(ex.add(40, 2) === 42, 'add');
must(call('ping').data.pong === true, 'ping');
const k1 = call('random_key').data.curve25519_public, k2 = call('random_key').data.curve25519_public;
must(k1 !== k2, 'aléa WASI');
const ob = call('megolm_outbound_new').data;
const ib = call('megolm_inbound_new', JSON.stringify({ session_key: ob.session_key })).data;
for (const t of ['Bonjour Tchap', 'é à ü 🔐']) {
  const e = call('megolm_outbound_encrypt', JSON.stringify({ handle: ob.handle, plaintext: t })).data;
  const d = call('megolm_inbound_decrypt', JSON.stringify({ handle: ib.handle, message: e.message })).data;
  must(d.plaintext === t, 'roundtrip Megolm');
}
console.log('OK : paliers 0 et 1 validés hors JVM');
