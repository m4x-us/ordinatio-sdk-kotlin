// Brings in another version of @ordinatio/sdk-contract: `node scripts/sync-contract.mts <version> [--update]`. Without --update it only says whether the pinned file matches that version.
import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { copyFileSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..');
const version = process.argv[2];
if (version === undefined || !/^\d+\.\d+\.\d+$/.test(version)) throw new Error('Usage: node scripts/sync-contract.mts <x.y.z> [--update]');
const target = join(root, 'src/test/resources/openapi.json');
const tmp = mkdtempSync(join(tmpdir(), 'sdk-contract-'));
try {
  const name = execFileSync('npm', ['pack', `@ordinatio/sdk-contract@${version}`, '--silent'], { cwd: tmp, encoding: 'utf8' }).trim().split('\n').pop() as string;
  execFileSync('tar', ['xzf', name], { cwd: tmp });
  const fetched = join(tmp, 'package/openapi.json');
  const sha = createHash('sha256').update(readFileSync(fetched)).digest('hex');
  const pinned = readFileSync(join(root, 'contract.pin'), 'utf8').trim().split(/\s+/);
  const same = pinned[0] === `@ordinatio/sdk-contract@${version}` && pinned[1] === sha;
  console.log(same ? `The pinned file is @ordinatio/sdk-contract@${version}.` : `The pinned file (${pinned[0]}) is not @ordinatio/sdk-contract@${version}.`);
  if (process.argv.includes('--update')) {
    copyFileSync(fetched, target);
    writeFileSync(join(root, 'contract.pin'), `@ordinatio/sdk-contract@${version} ${sha}\n`);
    console.log('Updated the contract file and the pin. Now run node scripts/generate.mts.');
  } else if (!same) process.exitCode = 1;
} finally {
  rmSync(tmp, { recursive: true, force: true });
}
