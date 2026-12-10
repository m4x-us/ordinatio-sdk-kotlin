// Checks of the generator: the Kotlin sources on disk are what a fresh run writes, the contract file is the pinned one, and every operation has its typed method.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { cpSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..');
const read = (path: string): string => readFileSync(join(root, path), 'utf8');
const contractFile = 'src/test/resources/openapi.json';
const generated = 'src/main/kotlin/ai/ordinatio/sdk/generated';

test('the generated files are what a fresh run writes', () => {
  const out = execFileSync('node', [join(root, 'scripts/generate.mts'), '--check'], { encoding: 'utf8' });
  assert.match(out, /match the contract/);
});

test('the contract file is the pinned one', () => {
  const [name, sha] = read('contract.pin').trim().split(/\s+/);
  assert.equal(name, '@ordinatio/sdk-contract@0.1.0');
  assert.equal(createHash('sha256').update(readFileSync(join(root, contractFile))).digest('hex'), sha);
  assert.equal(JSON.parse(read(contractFile)).info.version, '0.1.0');
});

test('a run against a contract file that is not the pinned one is refused', () => {
  const tmp = mkdtempSync(join(tmpdir(), 'sdk-kotlin-gen-'));
  try {
    cpSync(join(root, 'scripts'), join(tmp, 'scripts'), { recursive: true });
    mkdirSync(join(tmp, 'src/test/resources'), { recursive: true });
    writeFileSync(join(tmp, contractFile), `${read(contractFile)}\n `);
    writeFileSync(join(tmp, 'contract.pin'), read('contract.pin'));
    assert.throws(() => execFileSync('node', [join(tmp, 'scripts/generate.mts')], { encoding: 'utf8', stdio: 'pipe' }), /not the pinned one/);
    writeFileSync(join(tmp, contractFile), read(contractFile));
    writeFileSync(join(tmp, 'contract.pin'), read('contract.pin').replace(/[0-9a-f]{64}/, '0'.repeat(64)));
    assert.throws(() => execFileSync('node', [join(tmp, 'scripts/generate.mts')], { encoding: 'utf8', stdio: 'pipe' }), /not the pinned one/);
  } finally {
    rmSync(tmp, { recursive: true, force: true });
  }
});

test('every operation has a typed function and a table row, and no placeholder is left', () => {
  const contract = JSON.parse(read(contractFile));
  const ids: string[] = Object.values<Record<string, { operationId: string }>>(contract.paths).flatMap((item) => Object.values(item).map((op) => op.operationId));
  assert.equal(ids.length, 85);
  const methods = read(`${generated}/Methods.kt`);
  const table = read(`${generated}/Operations.kt`);
  for (const id of ids) {
    assert.ok(methods.includes(`public suspend fun OrdinatioClient.${id}(`), `no function for ${id}`);
    assert.ok(table.includes(`\n    ${id}(OperationInfo(`), `no table row for ${id}`);
  }
  for (const text of [methods, table, read(`${generated}/Models.kt`)]) assert.ok(!text.includes('⟦'), 'a placeholder was left');
});

test('answers are open and requests are closed in the generated types', () => {
  const models = read(`${generated}/Models.kt`);
  const contract = JSON.parse(read(contractFile));
  assert.equal(contract['x-ordinatio-answers-open'], true);
  assert.ok(/@Serializable\npublic data class Person\(/.test(models), 'an answer type is not serializable');
  assert.ok(!/@Serializable\npublic data class PersonUpdate\(/.test(models), 'a request type can be decoded');
  assert.ok(/public data class PersonUpdate\([\s\S]*?public fun toJson\(\): JsonObject/.test(models), 'a request type cannot write its JSON');
});

test('every Kotlin code block of the README is the compiled example it points to', () => {
  const readme = read('README.md');
  const examples = read('src/test/kotlin/ai/ordinatio/sdk/ReadmeExamples.kt').split('\n');
  const blocks = [...readme.matchAll(/(<!-- example: ([a-zA-Z ]+) -->\n)?```kotlin\n([\s\S]*?)\n```/g)];
  assert.ok(blocks.length >= 5, 'the README lost its code blocks');
  const seen = new Set<string>();
  for (const [, marker, name, code] of blocks) {
    assert.ok(marker !== undefined, `a kotlin block of the README has no "<!-- example: NAME -->" line above it:\n${code}`);
    if (name === 'not compiled') continue;
    const start = examples.findIndex((line) => line.trim() === `// example: ${name}`);
    assert.ok(start >= 0, `no region "${name}" in ReadmeExamples.kt`);
    const end = examples.findIndex((line, i) => i > start && line.trim() === '// end example');
    const region = examples.slice(start + 1, end).map((line) => line.replace(/^ {8}/, '')).join('\n');
    assert.equal(code, region, `the README block "${name}" differs from its compiled example`);
    seen.add(name as string);
  }
  const regions = examples.filter((line) => /^\s*\/\/ example: /.test(line)).map((line) => line.trim().replace('// example: ', ''));
  assert.deepEqual([...seen].sort(), regions.sort(), 'a compiled example is not in the README');
});

test('a body that is optional in the contract becomes an optional parameter that is sent only when given', () => {
  const tmp = mkdtempSync(join(tmpdir(), 'sdk-kotlin-optional-'));
  try {
    cpSync(join(root, 'scripts'), join(tmp, 'scripts'), { recursive: true });
    mkdirSync(join(tmp, 'src/test/resources'), { recursive: true });
    const doc = JSON.parse(read(contractFile));
    doc.paths['/people'].post.requestBody.required = false;
    const text = JSON.stringify(doc);
    writeFileSync(join(tmp, contractFile), text);
    writeFileSync(join(tmp, 'contract.pin'), `@ordinatio/sdk-contract@0.1.0 ${createHash('sha256').update(text).digest('hex')}\n`);
    execFileSync('node', [join(tmp, 'scripts/generate.mts')], { encoding: 'utf8', stdio: 'pipe' });
    const methods = readFileSync(join(tmp, `${generated}/Methods.kt`), 'utf8');
    const start = methods.indexOf('public suspend fun OrdinatioClient.postPeople(');
    const block = methods.slice(start, methods.indexOf('\n}\n', start));
    assert.ok(block.includes('body: PersonCreate? = null'), block);
    assert.ok(block.includes('body = body?.toJson()'), block);
    assert.ok(!block.includes('body = body.toJson()'), block);
    const info = readFileSync(join(tmp, `${generated}/Operations.kt`), 'utf8');
    assert.ok(/postPeople\(OperationInfo\([^\n]*body = BodyKind\.OPTIONAL\)\)/.test(info), 'the operation table does not say the body is optional');
  } finally {
    rmSync(tmp, { recursive: true, force: true });
  }
});

test('a property named like a secret prints as stars in the generated type, and only such properties', () => {
  const models = read(`${generated}/Models.kt`);
  assert.match(models, /secret=\*\*\*\)"/);
  assert.ok(!/token=\*\*\*/.test(models.replace(/secret=\*\*\*/g, '')), 'a property that is not a secret is masked');
  const tmp = mkdtempSync(join(tmpdir(), 'sdk-kotlin-masked-'));
  try {
    cpSync(join(root, 'scripts'), join(tmp, 'scripts'), { recursive: true });
    mkdirSync(join(tmp, 'src/test/resources'), { recursive: true });
    writeFileSync(join(tmp, contractFile), read(contractFile));
    writeFileSync(join(tmp, 'contract.pin'), read('contract.pin'));
    const out = execFileSync('node', [join(tmp, 'scripts/generate.mts')], { encoding: 'utf8' });
    assert.match(out, /Masked in toString: WebhookCreated\.secret, WebhookCreatedIdOnly\.secret/);
  } finally {
    rmSync(tmp, { recursive: true, force: true });
  }
});

test('OkHttp is an api dependency, because the public OkHttpTransport takes an OkHttpClient', () => {
  const build = read('build.gradle.kts');
  assert.match(build, /\n\s+api\("com\.squareup\.okhttp3:okhttp:/);
  assert.ok(!/implementation\("com\.squareup\.okhttp3:okhttp:/.test(build), 'OkHttp must not be an implementation dependency');
});
