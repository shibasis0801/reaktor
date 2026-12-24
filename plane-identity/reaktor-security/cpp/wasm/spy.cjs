const nodeCrypto = require('node:crypto');
const real = globalThis.crypto;
const fill = real.getRandomValues.bind(real);
const mode = process.env.RSEC_ENTROPY || 'pass';
const seen = { getRandomValues: 0, bytes: 0, largest: 0, randomFillSync: 0, mathRandom: 0 };
const getRandomValues = (view) => {
  seen.getRandomValues += 1;
  seen.bytes += view.byteLength;
  seen.largest = Math.max(seen.largest, view.byteLength);
  if (mode === 'refuse') throw new Error('entropy refused by the spy');
  if (mode === 'zero') return view.fill(0);
  return fill(view);
};
Object.defineProperty(globalThis, 'crypto', {
  configurable: true,
  enumerable: true,
  writable: true,
  value: { getRandomValues, subtle: real.subtle, randomUUID: () => real.randomUUID() },
});
const randomFillSync = nodeCrypto.randomFillSync;
nodeCrypto.randomFillSync = (...args) => {
  seen.randomFillSync += 1;
  return randomFillSync(...args);
};
const mathRandom = Math.random;
Math.random = () => {
  seen.mathRandom += 1;
  return mathRandom();
};
process.on('exit', (code) => {
  const installed = globalThis.crypto.getRandomValues === getRandomValues;
  process.stderr.write(`entropy ${JSON.stringify({ mode, installed, exit: code, ...seen })}\n`);
});
