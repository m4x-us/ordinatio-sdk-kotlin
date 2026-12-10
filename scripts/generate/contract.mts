// Reading the contract: the schemas, the operations with their x-ordinatio facts, and which schemas are used by requests and which by answers.
import { readFileSync } from 'node:fs';

export type Node = Record<string, any>;

export interface Operation {
  id: string;
  method: string;
  path: string;
  summary: string;
  pathParams: string[];
  queryParams: Param[];
  bodyRef: string | undefined;
  bodyRequired: boolean;
  success: Array<{ status: number; ref: string }>;
  retry: string;
  idempotency: string;
  shape: string;
  areas: 'full' | string[];
  expectedVersion: boolean;
  dryRunSkipsKey: boolean;
  repeatAnswersNotFound: boolean;
  idOnlyAnswer: boolean;
}

export interface Param {
  name: string;
  required: boolean;
  schema: Node;
}

export interface Contract {
  version: string;
  apiVersion: string;
  schemas: Record<string, Node>;
  operations: Operation[];
  requestSchemas: Set<string>;
  answerSchemas: Set<string>;
  sha256: string;
}

export const refName = (ref: string): string => ref.slice(ref.lastIndexOf('/') + 1);

function refsIn(node: unknown, found: Set<string>): void {
  if (Array.isArray(node)) node.forEach((n) => refsIn(n, found));
  else if (node !== null && typeof node === 'object') {
    for (const [key, value] of Object.entries(node)) {
      if (key === '$ref' && typeof value === 'string' && value.startsWith('#/components/schemas/')) found.add(refName(value));
      else refsIn(value, found);
    }
  }
}

function closure(roots: Iterable<string>, schemas: Record<string, Node>): Set<string> {
  const seen = new Set<string>();
  const queue = [...roots];
  while (queue.length > 0) {
    const name = queue.pop() as string;
    if (seen.has(name)) continue;
    seen.add(name);
    const next = new Set<string>();
    refsIn(schemas[name], next);
    next.forEach((n) => queue.push(n));
  }
  return seen;
}

export function loadContract(file: string, sha256: string): Contract {
  const doc = JSON.parse(readFileSync(file, 'utf8')) as Node;
  const schemas = doc.components.schemas as Record<string, Node>;
  const params = doc.components.parameters as Record<string, Node>;
  const operations: Operation[] = [];
  const requestRoots = new Set<string>();
  const answerRoots = new Set<string>();
  for (const [path, item] of Object.entries<Node>(doc.paths).sort(([a], [b]) => a.localeCompare(b))) {
    for (const [method, op] of Object.entries<Node>(item)) {
      const all: Node[] = (op.parameters ?? []).map((p: Node) => (p.$ref !== undefined ? params[refName(p.$ref)] : p)) as Node[];
      const body = op.requestBody?.content?.['application/json']?.schema;
      const success: Operation['success'] = [];
      for (const [status, response] of Object.entries<Node>(op.responses)) {
        const schema = response.content?.['application/json']?.schema;
        if (schema?.$ref === undefined) throw new Error(`${op.operationId} ${status}: the answer has no named schema`);
        answerRoots.add(refName(schema.$ref));
        if (status.startsWith('2')) success.push({ status: Number(status), ref: refName(schema.$ref) });
      }
      if (body !== undefined && body.$ref === undefined) throw new Error(`${op.operationId}: the body has no named schema`);
      if (body !== undefined) requestRoots.add(refName(body.$ref));
      operations.push({
        id: op.operationId,
        method: method.toUpperCase(),
        path,
        summary: op.summary ?? '',
        pathParams: all.filter((p) => p.in === 'path').map((p) => p.name),
        queryParams: all.filter((p) => p.in === 'query').map((p) => ({ name: p.name, required: p.required === true, schema: p.schema })),
        bodyRef: body === undefined ? undefined : refName(body.$ref),
        bodyRequired: op.requestBody?.required === true,
        success: success.sort((a, b) => a.status - b.status),
        retry: op['x-ordinatio-retry'],
        idempotency: op['x-ordinatio-idempotency'],
        shape: op['x-ordinatio-answer-shape'],
        areas: op['x-ordinatio-areas'],
        expectedVersion: op['x-ordinatio-expected-version'] === true,
        dryRunSkipsKey: op['x-ordinatio-dry-run-skips-key'] === true,
        repeatAnswersNotFound: op['x-ordinatio-repeat-answers-not-found'] === true,
        idOnlyAnswer: op['x-ordinatio-answer-may-be-id-only'] === true,
      });
    }
  }
  operations.sort((a, b) => a.id.localeCompare(b.id));
  return { version: doc.info.version, apiVersion: doc['x-ordinatio-api-version'], schemas, operations, requestSchemas: closure(requestRoots, schemas), answerSchemas: closure(answerRoots, schemas), sha256 };
}
