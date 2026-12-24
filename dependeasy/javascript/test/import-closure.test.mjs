import assert from 'node:assert/strict';
import {mkdirSync, mkdtempSync, readFileSync, realpathSync, rmSync, symlinkSync, writeFileSync} from 'node:fs';
import {join} from 'node:path';
import {tmpdir} from 'node:os';
import test from 'node:test';
import {generateImportClosure} from '../kernel/cloudflare/import-closure.mjs';

test('import closure seals source files from a declared sibling root', context => {
    const checkout = realpathSync(mkdtempSync(join(tmpdir(), 'dependeasy-import-closure-')));
    context.after(() => rmSync(checkout, {recursive: true, force: true}));
    const workspace = join(checkout, 'product');
    const bundle = join(workspace, 'bundle');
    const services = join(checkout, 'services');
    mkdirSync(bundle, {recursive: true});
    mkdirSync(services);
    writeFileSync(join(bundle, 'package.json'), JSON.stringify({name: 'workspace-library', main: 'main.js'}));
    writeFileSync(join(bundle, 'main.js'), 'export const value = true;');
    const worker = join(services, 'worker.ts');
    writeFileSync(worker, "import {value} from 'workspace-library';");

    const input = {workspace, bundle, sourcePaths: [worker], output: 'imports.json'};
    assert.throws(() => generateImportClosure(input), /dependency escapes its root/);
    const result = generateImportClosure({...input, sourceRoots: [services]});
    assert.equal(result.imports, 1);
    const manifest = JSON.parse(readFileSync(result.manifest, 'utf8'));
    assert.deepEqual(manifest.imports['workspace-library'].map(file => file.path), ['main.js', 'package.json']);

    const outside = join(checkout, 'outside.ts');
    writeFileSync(outside, "import 'workspace-library';");
    const link = join(services, 'escape.ts');
    symlinkSync(outside, link);
    assert.throws(() => generateImportClosure({...input, sourcePaths: [link], sourceRoots: [services]}), /dependency escapes its root/);
});
