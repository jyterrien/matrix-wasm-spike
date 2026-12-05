// Test de bout en bout du module Wasm SANS la JVM (Node >= 20) : deux machines (Alice, Bob) et un faux homeserver en mémoire.
// Usage : node e2e-node.mjs <module.wasm>
import { WASI } from 'node:wasi';
import { readFileSync } from 'node:fs';

const file = process.argv[2];
if (!file) { console.error('usage: node e2e-node.mjs <module.wasm>'); process.exit(2); }
const mod = await WebAssembly.compile(readFileSync(file));
const imports = WebAssembly.Module.imports(mod);
const foreign = imports.filter(i => i.module !== 'wasi_snapshot_preview1' && !(i.module === 'env' && i.name === 'memory'));
if (foreign.length) { console.error('IMPORTS NON-WASI :', foreign); process.exit(1); }

const enc = new TextEncoder(), dec = new TextDecoder();
async function machine() {
  const wasi = new WASI({ version: 'preview1', args: [], env: {} });
  const importObject = { ...wasi.getImportObject() };
  if (imports.some(i => i.module === 'env' && i.name === 'memory'))
    importObject.env = { memory: new WebAssembly.Memory({ initial: 64, maximum: 16384, shared: true }) };
  const inst = await WebAssembly.instantiate(mod, importObject);
  wasi.initialize(inst);
  const ex = inst.exports;
  const put = (s) => { const b = enc.encode(s); const p = ex.alloc(b.length); new Uint8Array(ex.memory.buffer, p, b.length).set(b); return [p, b.length]; };
  return (op, req = {}) => {
    const [po, lo] = put(op), [pr, lr] = put(JSON.stringify(req));
    const packed = BigInt.asUintN(64, ex.invoke(po, lo, pr, lr));
    const ptr = Number(packed >> 32n), len = Number(packed & 0xFFFFFFFFn);
    const out = JSON.parse(dec.decode(new Uint8Array(ex.memory.buffer, ptr, len).slice()));
    ex.dealloc(ptr, len); ex.dealloc(po, lo); ex.dealloc(pr, lr);
    return out;
  };
}
const ok = (r, what) => { if (!r.ok) { console.error('ECHEC', what, JSON.stringify(r)); process.exit(1); } return r.data; };

// ---- faux homeserver
const server = {
  devices: new Map(), otks: new Map(), toDevice: new Map(),
  handle(user, req) {
    const b = req.body;
    switch (req.kind) {
      case 'keys_upload': {
        if (b.device_keys) { const dk = b.device_keys; if (!this.devices.has(dk.user_id)) this.devices.set(dk.user_id, new Map()); this.devices.get(dk.user_id).set(dk.device_id, dk); }
        const key = `${user.id}|${user.device}`;
        const list = this.otks.get(key) ?? []; for (const [id, k] of Object.entries(b.one_time_keys ?? {})) list.push([id, k]); this.otks.set(key, list);
        return { one_time_key_counts: { signed_curve25519: list.length } };
      }
      case 'keys_query': {
        const out = {};
        for (const u of Object.keys(b.device_keys)) if (this.devices.has(u)) out[u] = Object.fromEntries(this.devices.get(u));
        return { device_keys: out, failures: {} };
      }
      case 'keys_claim': {
        const out = {};
        for (const [u, devs] of Object.entries(b.one_time_keys)) for (const d of Object.keys(devs)) {
          const list = this.otks.get(`${u}|${d}`) ?? []; const e = list.shift();
          if (e) { (out[u] ??= {})[d] = { [e[0]]: e[1] }; }
        }
        return { one_time_keys: out, failures: {} };
      }
      case 'to_device': {
        const type = decodeURIComponent(req.path.split('/sendToDevice/')[1].split('/')[0]);
        for (const [u, devs] of Object.entries(b.messages)) for (const [d, content] of Object.entries(devs)) {
          const targets = d === '*' ? [...(this.devices.get(u)?.keys() ?? [])] : [d];
          for (const t of targets) { const k = `${u}|${t}`; (this.toDevice.get(k) ?? this.toDevice.set(k, []).get(k)).push({ type, sender: user.id, content }); }
        }
        return {};
      }
      default: throw new Error('requête non gérée par le faux serveur : ' + req.kind);
    }
  },
  sync(user) {
    const k = `${user.id}|${user.device}`; const events = this.toDevice.get(k) ?? []; this.toDevice.set(k, []);
    return { next_batch: 's' + Math.random(), device_one_time_keys_count: { signed_curve25519: (this.otks.get(k) ?? []).length },
             to_device: { events }, device_lists: { changed: [], left: [] } };
  },
};

function pump(call, user) {
  for (let round = 0; round < 10; round++) {
    const reqs = ok(call('outgoing_requests'), 'outgoing_requests').requests;
    if (!reqs.length) return;
    for (const r of reqs) ok(call('mark_request_as_sent', { request_id: r.request_id, kind: r.kind, response: JSON.stringify(server.handle(user, r)) }), 'mark ' + r.kind);
  }
  throw new Error('pompe : trop de tours');
}
const run = (call, user, requests) => { for (const r of requests) ok(call('mark_request_as_sent', { request_id: r.request_id, kind: r.kind, response: JSON.stringify(server.handle(user, r)) }), 'mark ' + r.kind); };

const alice = { id: '@alice:example.org', device: 'ALICE' }, bob = { id: '@bob:example.org', device: 'BOB' };
const A = await machine(), B = await machine();
ok(A('machine_new', { user_id: alice.id, device_id: alice.device }), 'alice new');
ok(B('machine_new', { user_id: bob.id, device_id: bob.device }), 'bob new');
for (const [call, u] of [[A, alice], [B, bob]]) { pump(call, u); ok(call('receive_sync', { sync: server.sync(u) }), 'sync'); pump(call, u); }
console.log('1. appareils démarrés ; clés à usage unique :', server.otks.get('@alice:example.org|ALICE')?.length, server.otks.get('@bob:example.org|BOB')?.length);

const room = '!room:example.org', members = [alice.id, bob.id];

// ---- Alice prépare puis chiffre
ok(A('update_tracked_users', { users: members }), 'tracked');
pump(A, alice);
for (let i = 0; i < 5; i++) {
  const m = ok(A('get_missing_sessions', { users: members }), 'missing').request;
  if (!m) break;
  run(A, alice, [m]);
}
const share = ok(A('share_room_key', { room_id: room, users: members }), 'share').requests;
run(A, alice, share);
console.log('2. clé de salon partagée :', share.length, 'requête(s) to-device');
const sent = ok(A('encrypt', { room_id: room, event_type: 'm.room.message', content: { msgtype: 'm.text', body: 'Bonjour Bob 🔐' } }), 'encrypt').content;
console.log('3. chiffré :', sent.algorithm, '| texte clair visible ?', JSON.stringify(sent).includes('Bonjour'));

// ---- Bob : avant d'avoir reçu la clé, puis après
const event = { type: 'm.room.encrypted', event_id: '$e1', sender: alice.id, origin_server_ts: Date.now(), content: sent };
const early = B('decrypt', { room_id: room, event });
console.log('4. avant réception de la clé :', early.ok ? 'DÉCHIFFRÉ (inattendu)' : early.code);
if (early.ok || early.code !== 'missing_room_key') process.exit(1);
const s = ok(B('receive_sync', { sync: server.sync(bob) }), 'bob sync');
console.log('5. Bob reçoit', s.to_device_events.length, 'événement(s) to-device, clés de salon traitées :', s.room_key_infos);
const dec1 = ok(B('decrypt', { room_id: room, event }), 'decrypt');
console.log('6. déchiffré :', JSON.stringify(dec1.event.content), '| clé Curve25519 de l\'expéditeur :', dec1.sender_curve25519_key);
if (dec1.event.content.body !== 'Bonjour Bob 🔐') { console.error('ECHEC : contenu différent'); process.exit(1); }

// ---- second message : la clé de salon est déjà partagée
const sent2 = ok(A('encrypt', { room_id: room, event_type: 'm.room.message', content: { msgtype: 'm.text', body: 'Deuxième message' } }), 'encrypt2').content;
const dec2 = ok(B('decrypt', { room_id: room, event: { ...event, event_id: '$e2', content: sent2 } }), 'decrypt2');
if (dec2.event.content.body !== 'Deuxième message') { console.error('ECHEC message 2'); process.exit(1); }
console.log('7. deuxième message déchiffré sans nouveau partage');
console.log('OK : flux E2EE complet validé hors JVM');
