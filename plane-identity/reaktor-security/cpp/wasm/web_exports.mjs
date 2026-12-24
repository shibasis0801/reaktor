import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';

const [glue, header, ...dropped] = process.argv.slice(2);
const source = readFileSync(glue, 'utf8');
const declared = new Set([...readFileSync(header, 'utf8').matchAll(/(rsec_[a-z0-9_]+)\(/g)].map((match) => match[1]));
const module = new WebAssembly.Module(readFileSync(glue.replace(/\.mjs$/, '.wasm')));
const imports = WebAssembly.Module.imports(module).map((entry) => `${entry.module}.${entry.name}`);
const { default: createRsec } = await import(pathToFileURL(glue).href);
const rsec = await createRsec({
  instantiateWasm(info, receive) {
    WebAssembly.instantiate(module, info).then(receive);
    return {};
  },
});

for (const name of dropped) assert.ok(declared.has(name), `${name} is no longer declared in rsec.h`);
const expected = [...declared].filter((name) => !dropped.includes(name)).sort();
const exported = Object.keys(rsec)
  .filter((name) => name.startsWith('_rsec_') && typeof rsec[name] === 'function')
  .map((name) => name.slice(1))
  .sort();
assert.deepEqual(exported, expected);
assert.equal(typeof rsec._malloc, 'function');
assert.equal(typeof rsec._free, 'function');
assert.ok(rsec.HEAPU8 instanceof Uint8Array);
assert.equal(rsec._rsec_abi_version(), 2);
assert.deepEqual(imports.filter((name) => name.includes('syscall')), []);
assert.doesNotMatch(source, /syscall/i);
assert.doesNotMatch(source, /node:/);
assert.match(source, /crypto\.getRandomValues/);
assert.match(source, /export default createRsec;?\s*$/);

console.log(`web module: ${expected.length} rsec functions exported, ${dropped.length} dropped, ${imports.length} imports, abi v${rsec._rsec_abi_version()}, no syscalls`);
