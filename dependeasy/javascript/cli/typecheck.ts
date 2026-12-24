#!/usr/bin/env node
import { existsSync } from 'node:fs';
import { resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { checkTypes, CommandFailure } from '../api/process.ts';

const arguments_ = process.argv.slice(2);
let root = process.cwd();
if (arguments_[0] === '--self') {
  root = fileURLToPath(new URL('..', import.meta.url));
  const checkout = resolve(root, '../..');
  const monorepo = existsSync(resolve(checkout, '.dependeasy-ownership.json')) && !existsSync(resolve(root, '../.git'));
  const defaultBuildInfo = monorepo
    ? resolve(checkout, '.stash/dependeasy/javascript/tsconfig.tsbuildinfo')
    : 'tsconfig.tsbuildinfo';
  const buildInfo = process.env.DEPENDEASY_TS_BUILD_INFO_FILE || defaultBuildInfo;
  arguments_.splice(0, 1, '--project', 'tsconfig.json', '--incremental', '--tsBuildInfoFile', buildInfo);
}

checkTypes(arguments_, root).catch(error => {
  if (!(error instanceof CommandFailure)) console.error(error.message);
  process.exitCode = error instanceof CommandFailure ? error.exitCode : 1;
});
