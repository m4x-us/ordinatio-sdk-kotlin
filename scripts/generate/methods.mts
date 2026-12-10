// The Kotlin side of the operations: the operation table, one typed method per operation, the paging methods, and the page accessors.
import type { Contract, Operation } from './contract.mts';
import { type Models, type Ref, typeText } from './models.mts';
import { camel, constName, ident, kString, lowerFirst, pascal, schemaName } from './names.mts';

export interface QueryArg {
  kt: string;
  wire: string;
  type: string;
  enumLike: boolean;
  required: boolean;
  isInt: boolean;
  ref: Ref;
}

const bodyType = (op: Operation): string => schemaName(op.bodyRef!);

export function queryArgs(op: Operation, models: Models): QueryArg[] {
  return op.queryParams.map((q) => {
    const ref = models.refFor(q.schema, { pos: 'request', hint: [pascal(op.id), q.name], owner: op.id, nested: [], used: new Set() });
    if (ref.k !== 'str' && ref.k !== 'int' && ref.k !== 'named') throw new Error(`${op.id}: query ${q.name} has an unsupported type`);
    return { kt: ident(camel(q.name)), wire: q.name, type: typeText(ref), enumLike: ref.k === 'named', required: q.required, isInt: ref.k === 'int', ref };
  });
}

export function returnType(op: Operation): string {
  const types = [...new Set(op.success.map((s) => schemaName(s.ref)))];
  return types.length === 1 ? types[0]! : `${pascal(op.id)}Answer`;
}

/** The parameters in the order a caller reads them: path ids, the body when it is required, required query values, the optional ones, an optional body, then the options. */
function params(op: Operation, queries: QueryArg[], extra: string[] = []): string[] {
  return [
    ...op.pathParams.map((p) => `${ident(camel(p))}: String`),
    ...(op.bodyRef !== undefined && op.bodyRequired ? [`body: ${bodyType(op)}`] : []),
    ...queries.filter((q) => q.required).map((q) => `${q.kt}: ${q.type}`),
    ...queries.filter((q) => !q.required).map((q) => `${q.kt}: ${q.type}? = null`),
    ...(op.bodyRef !== undefined && !op.bodyRequired ? [`body: ${bodyType(op)}? = null`] : []),
    ...extra,
    'options: CallOptions = CallOptions()',
  ];
}

function args(op: Operation, queries: QueryArg[], override: Record<string, string> = {}): string {
  return [
    ...op.pathParams.map((p) => `${ident(camel(p))} = ${ident(camel(p))}`),
    ...queries.map((q) => `${q.kt} = ${override[q.kt] ?? q.kt}`),
    ...(op.bodyRef === undefined ? [] : ['body = body']),
    'options = options',
  ].join(', ');
}

function method(op: Operation, queries: QueryArg[]): string[] {
  const lines = [`/** ${op.summary.replace(/\s+/g, ' ').replace(/\*\//g, '* /')} \`${op.method} ${op.path}\` */`];
  lines.push(`public suspend fun OrdinatioClient.${op.id}(${params(op, queries).join(', ')}): ${returnType(op)} {`);
  lines.push('    val query = mutableListOf<QueryItem>()');
  for (const q of queries) {
    const value = q.enumLike ? `QueryValue.Text(${q.kt}.wire)` : q.isInt ? `QueryValue.Number(${q.kt})` : `QueryValue.Text(${q.kt})`;
    if (q.required) lines.push(`    query.add(QueryItem(${kString(q.wire)}, ${value}))`);
    else lines.push(`    if (${q.kt} != null) query.add(QueryItem(${kString(q.wire)}, ${value}))`);
  }
  const path = op.pathParams.length === 0 ? 'emptyMap()' : `mapOf(${op.pathParams.map((p) => `${kString(p)} to ${ident(camel(p))}`).join(', ')})`;
  const body = op.bodyRef === undefined ? 'null' : op.bodyRequired ? 'body.toJson()' : 'body?.toJson()';
  lines.push(`    val answer = callRaw(OrdinatioOperation.${op.id}, path = ${path}, query = query, body = ${body}, options = options)`);
  const refs = [...new Set(op.success.map((s) => s.ref))];
  if (refs.length === 1) lines.push(`    return decode(${returnType(op)}.serializer(), answer)`);
  else {
    lines.push('    return when (answer.meta.status) {');
    for (const s of op.success) lines.push(`        ${s.status} -> ${returnType(op)}.${s.status === 200 ? 'Ok' : 'Created'}(decode(${schemaName(s.ref)}.serializer(), answer))`);
    lines.push('        else -> throw unexpectedStatus(answer)', '    }');
  }
  return [...lines, '}'];
}

function accessName(type: string): string {
  return `${lowerFirst(type)}Access`;
}

function pageMethods(op: Operation, queries: QueryArg[], cursorList: boolean, itemType: string): string[] {
  const type = returnType(op);
  const startName = cursorList ? 'cursor' : 'page';
  if (!queries.some((q) => q.kt === startName)) throw new Error(`${op.id}: no ${startName} query value`);
  const first = cursorList ? 'PageStart.Cursor(cursor)' : 'PageStart.Page(page ?: 1L)';
  const closure = cursorList ? 'next, _' : '_, number';
  const withStart = args(op, queries, { [startName]: cursorList ? 'next' : 'number' });
  const header = params(op, queries, ['paging: PagingOptions = PagingOptions()']).join(', ');
  const forwarded = [...op.pathParams.map((p) => `${ident(camel(p))} = ${ident(camel(p))}`), ...queries.map((q) => `${q.kt} = ${q.kt}`), ...(op.bodyRef === undefined ? [] : ['body = body']), 'paging = paging', 'options = options'].join(', ');
  return [
    `/** Every page of \`${op.id}\`, as the full answers. The first page is the one you ask for; the next ones come from the server. Cancelling the collector ends the walk. */`,
    `public fun OrdinatioClient.${op.id}Pages(${header}): Flow<${type}> =`,
    `    pageFlow(${first}, paging, ${accessName(type)}) { ${closure} -> ${op.id}(${withStart}) }`,
    '',
    `/** Every row of \`${op.id}\`, page after page. The call options apply to every page request. */`,
    `public fun OrdinatioClient.${op.id}Items(${header}): Flow<${itemType}> =`,
    `    itemFlow(${op.id}Pages(${forwarded}), ${accessName(type)}, paging)`,
  ];
}

function infoLiteral(op: Operation): string {
  const areas = op.areas === 'full' ? 'Areas.Full' : `Areas.Only(listOf(${op.areas.map(kString).join(', ')}))`;
  const list = (items: string[]): string => `listOf(${items.map(kString).join(', ')})`;
  const body = op.bodyRef === undefined ? 'BodyKind.NONE' : op.bodyRequired ? 'BodyKind.REQUIRED' : 'BodyKind.OPTIONAL';
  const enumName = (s: string): string => s.replace(/-/g, '_').toUpperCase();
  return `OperationInfo(method = ${kString(op.method)}, path = ${kString(op.path)}, retry = RetryClass.${enumName(op.retry)}, idempotency = IdempotencyMode.${enumName(op.idempotency)}, shape = AnswerShape.${enumName(op.shape)}, areas = ${areas}, expectedVersion = ${op.expectedVersion}, dryRunSkipsKey = ${op.dryRunSkipsKey}, repeatAnswersNotFound = ${op.repeatAnswersNotFound}, idOnlyAnswer = ${op.idOnlyAnswer}, pathParams = ${list(op.pathParams)}, queryParams = ${list(op.queryParams.map((q) => q.name))}, requiredQuery = ${list(op.queryParams.filter((q) => q.required).map((q) => q.name))}, body = ${body})`;
}

const FILE_HEAD = ['@file:Suppress("RedundantVisibilityModifier", "unused", "MaxLineLength")', '', 'package ai.ordinatio.sdk', ''];
const IMPORTS = ['import kotlinx.coroutines.flow.Flow', 'import kotlinx.serialization.json.JsonElement', 'import kotlinx.serialization.json.JsonPrimitive', ''];

export function operationsFile(contract: Contract, header: string): string {
  const lines = [header, ...FILE_HEAD, `internal const val GENERATED_CONTRACT_VERSION: String = ${kString(contract.version)}`, `internal const val GENERATED_API_VERSION: String = ${kString(contract.apiVersion)}`, '', "/** Every operation of the API, named by the contract's operation id. */", 'public enum class OrdinatioOperation(public val info: OperationInfo) {'];
  contract.operations.forEach((op, i) => lines.push(`    ${op.id}(${infoLiteral(op)})${i === contract.operations.length - 1 ? ';' : ','}`));
  lines.push('}');
  return `${lines.join('\n')}\n`;
}

interface PageShape {
  rows: string;
  nextCursor: boolean;
  page: boolean;
  itemType: string;
  hasId: boolean;
}

function pageShape(type: string, models: Models): PageShape | undefined {
  const info = models.infos.get(type);
  if (info?.kind !== 'struct' || info.pos !== 'answer') return undefined;
  const by = (json: string) => info.props.find((p) => p.json === json);
  const data = by('data');
  if (data === undefined || data.ref.k !== 'arr') return undefined;
  const cursor = by('next_cursor');
  const paged = by('page') !== undefined && by('limit') !== undefined && by('total') !== undefined;
  if (cursor === undefined && !paged) return undefined;
  const item = (data.ref as { of: Ref }).of;
  const itemInfo = item.k === 'named' ? models.infos.get(item.name) : undefined;
  const hasId = itemInfo?.kind === 'struct' && itemInfo.props.some((p) => p.json === 'id' && p.kind === 'plain' && p.ref.k === 'str');
  return { rows: data.kt, nextCursor: cursor !== undefined, page: paged, itemType: typeText(item), hasId };
}

export function methodsFile(contract: Contract, models: Models, header: string): string {
  const out: string[] = [];
  const answers: string[] = [];
  const accessors = new Map<string, string[]>();
  contract.operations.forEach((op) => {
    const queries = queryArgs(op, models);
    out.push(...(out.length === 0 ? [] : ['']));
    out.push(...method(op, queries));
    if (op.shape === 'cursor-list' || op.shape === 'page-list') {
      const type = returnType(op);
      const shape = pageShape(type, models);
      if (shape === undefined) throw new Error(`${type} is the answer of a paged operation but is not a list page`);
      out.push('', ...pageMethods(op, queries, op.shape === 'cursor-list', shape.itemType));
      const props = [`rows = { it.${shape.rows} }`];
      if (shape.nextCursor) props.push('nextCursor = { it.nextCursor }');
      if (shape.page) props.push('pageNumber = { it.page }', 'pageLimit = { it.limit }', 'total = { it.total }');
      if (shape.hasId) props.push('itemId = { it.id }');
      accessors.set(type, [`private val ${accessName(type)}: PageAccess<${type}, ${shape.itemType}> = PageAccess(${props.join(', ')})`]);
    }
    if (new Set(op.success.map((s) => s.ref)).size > 1) {
      answers.push(`/** The answer of \`${op.id}\`: which one depends on the status. */`, `public sealed interface ${returnType(op)} {`);
      for (const s of op.success) answers.push(`    public data class ${s.status === 200 ? 'Ok' : 'Created'}(public val value: ${schemaName(s.ref)}) : ${returnType(op)}`);
      answers.push('}', '');
    }
  });
  const text = [header, ...FILE_HEAD, ...IMPORTS, ...answers, ...[...accessors.values()].flat(), '', ...out];
  return `${text.join('\n')}\n`;
}

export function sampleExpr(ref: Ref, models: Models): string {
  switch (ref.k) {
    case 'str': return '"x"';
    case 'int': return '1L';
    case 'dbl': return '1.5';
    case 'bool': return 'true';
    case 'json': return 'JsonPrimitive("x")';
    case 'arr': return 'emptyList()';
    case 'map': return 'emptyMap()';
    case 'named': {
      const info = models.infos.get(ref.name);
      if (info?.kind === 'enum') return `${ref.name}.${constName(info.cases[0]!)}`;
      if (info?.kind === 'union') return `${ref.name}.Text("x")`;
      if (info?.kind !== 'struct') throw new Error(`No sample for ${ref.name}`);
      const args = info.props.filter((p) => p.kind === 'plain' || p.kind === 'nullable').map((p) => `${p.kt} = ${p.kind === 'nullable' ? 'null' : sampleExpr(p.ref, models)}`);
      return `${ref.name}(${args.join(', ')})`;
    }
  }
}

export function typedSmokeTests(contract: Contract, models: Models, header: string): string {
  const lines = [header, '@file:Suppress("unused", "MaxLineLength")', '', 'package ai.ordinatio.sdk', '', 'import kotlinx.serialization.json.JsonPrimitive', '', 'internal class GeneratedCall(val id: String, val run: suspend (OrdinatioClient) -> Unit)', '', 'internal object GeneratedCalls {', '    /** One call of every typed method with the smallest valid input. */', '    val all: List<GeneratedCall> = listOf('];
  for (const op of contract.operations) {
    const queries = queryArgs(op, models);
    const a = [
      ...op.pathParams.map((p) => `${ident(camel(p))} = "${p}1"`),
      ...queries.filter((q) => q.required).map((q) => `${q.kt} = ${sampleExpr(q.ref, models)}`),
      ...(op.bodyRef !== undefined && op.bodyRequired ? [`body = ${sampleExpr({ k: 'named', name: bodyType(op) }, models)}`] : []),
    ];
    lines.push(`        GeneratedCall(${kString(op.id)}) { c -> runCatching { c.${op.id}(${a.join(', ')}) } },`);
  }
  lines.push('    )', '}', '', 'internal object GeneratedDecoders {', '    /** Decodes a JSON answer as the named schema of the contract. Request-only schemas are not listed. */', '    val all: Map<String, (String) -> Unit> = mapOf(');
  for (const name of Object.keys(contract.schemas).sort()) {
    if (contract.requestSchemas.has(name)) continue;
    lines.push(`        ${kString(name)} to { text -> wireJson.decodeFromString(${schemaName(name)}.serializer(), text) },`);
  }
  return `${[...lines, '    )', '}'].join('\n')}\n`;
}
