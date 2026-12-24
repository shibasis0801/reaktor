import { readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { dirname, join } from 'node:path';
import { runCommand } from '../process/run.ts';

/** Resolves the TypeScript 7+ native Go compiler CLI (`typescript-native` alias or direct `typescript@7+`). */
export function resolveNativeTypeScriptCompiler(root = process.cwd()): string {
  const workspaceRequire = createRequire(join(root, 'package.json'));
  const runtimeRequire = createRequire(import.meta.url);
  const candidates = [
    () => workspaceRequire.resolve('typescript-native/package.json'),
    () => workspaceRequire.resolve('typescript/package.json'),
    () => runtimeRequire.resolve('typescript-native/package.json'),
  ];
  for (const locate of candidates) {
    try {
      const manifestPath = locate();
      const manifest = JSON.parse(readFileSync(manifestPath, 'utf8')) as { version?: string };
      const major = Number.parseInt((manifest.version ?? '0').split('.')[0], 10);
      if (major >= 7) return join(dirname(manifestPath), 'bin/tsc');
    } catch {
      // Fall through to the next candidate.
    }
  }
  throw new Error('Type checking requires the TypeScript 7+ native Go compiler (typescript-native or typescript@7+)');
}

/** The workspace owns the compiler; the API compatibility package is a separate dependency. */
export async function checkTypes(arguments_: readonly string[], root = process.cwd()): Promise<void> {
  const compiler = resolveNativeTypeScriptCompiler(root);
  if (arguments_[0] !== '--projects') {
    await runCommand(process.execPath, [compiler, ...arguments_], { cwd: root });
    return;
  }
  const projects = arguments_.slice(1);
  if (!projects.length) throw new Error('Type checking needs at least one project');
  await runCommand(process.execPath, [compiler, '--build', '--noEmit', ...projects], { cwd: root });
}
