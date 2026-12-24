import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const spy = fileURLToPath(new URL('./spy.cjs', import.meta.url));
const probe = process.argv[2];

const run = (mode) => {
  const result = spawnSync(process.execPath, ['--require', spy, probe], {
    encoding: 'utf8',
    env: { ...process.env, RSEC_ENTROPY: mode },
  });
  const report = result.stderr.split('\n').find((line) => line.startsWith('entropy '));
  assert.ok(report, `the spy did not report in ${mode} mode:\n${result.stderr}`);
  const seen = JSON.parse(report.slice('entropy '.length));
  assert.ok(seen.installed, `the spy was replaced in ${mode} mode`);
  assert.equal(seen.randomFillSync, 0, `node:crypto.randomFillSync was used in ${mode} mode`);
  assert.equal(seen.mathRandom, 0, `Math.random was used in ${mode} mode`);
  return { status: result.status, lines: result.stdout.split('\n').filter(Boolean), seen };
};

const live = [run('pass'), run('pass')];
for (const { status, lines, seen } of live) {
  assert.equal(status, 0);
  assert.equal(lines.length, 4);
  assert.ok(seen.getRandomValues > 0);
}
live[0].lines.forEach((line, index) => assert.notEqual(line, live[1].lines[index]));

const zeroed = [run('zero'), run('zero')];
for (const { status, seen } of zeroed) {
  assert.equal(status, 0);
  assert.ok(seen.getRandomValues > 0);
}
assert.deepEqual(zeroed[0].lines, zeroed[1].lines);
assert.notDeepEqual(zeroed[0].lines, live[0].lines);

const refused = run('refuse');
assert.notEqual(refused.status, 0);
assert.deepEqual(refused.lines, []);
assert.equal(refused.seen.getRandomValues, 1);

console.log(`entropy: ${live[0].seen.getRandomValues} draws per run, all through crypto.getRandomValues; zeroed draws give identical output; a refused draw stops the engine`);
