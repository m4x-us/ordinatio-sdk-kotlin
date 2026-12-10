// Test code that calls every typed method with EVERY query value and EVERY body field set, and lists what the contract says must reach the wire (names, keys, ids), so a renamed key or a missing field in the generated types fails a test.
import { type Contract, type Node, type Operation, refName } from './contract.mts';
import { type Models, type Ref } from './models.mts';
import { camel, constName, ident, kString } from './names.mts';
import { type QueryArg, queryArgs } from './methods.mts';

const isNullKind = (v: Node): boolean => v.type === 'null' && Object.keys(v).length === 1;

/** A JSON value for the schema with every property set, read from the contract only (never from the Kotlin types). */
export function sampleAll(schema: Node, contract: Contract): unknown {
  if (schema.$ref !== undefined) return sampleAll(contract.schemas[refName(schema.$ref)]!, contract);
  if (schema.const !== undefined) return schema.const;
  if (Array.isArray(schema.enum)) return schema.enum[0];
  if (schema.properties !== undefined) return Object.fromEntries(Object.entries<Node>(schema.properties).map(([k, v]) => [k, sampleAll(v, contract)]));
  if (Array.isArray(schema.anyOf)) return sampleAll(schema.anyOf.find((v: Node) => !isNullKind(v))!, contract);
  switch (schema.type) {
    case 'integer': return schema.minimum ?? 1;
    case 'number': return 1.5;
    case 'boolean': return true;
    case 'array': return [sampleAll(schema.items ?? {}, contract)];
    case 'object': return schema.additionalProperties === undefined || schema.additionalProperties === false ? {} : { k1: sampleAll(schema.additionalProperties, contract) };
    default: return 'x1';
  }
}

/** The Kotlin expression that builds `value` as the type `ref`. A key of the contract the Kotlin type lacks is an error, so the generator itself refuses a model that dropped a field. */
function expr(ref: Ref, value: unknown, models: Models, where: string): string {
  switch (ref.k) {
    case 'str': return kString(String(value));
    case 'int': return `${value}L`;
    case 'dbl': return Number.isInteger(value) ? `${value}.0` : String(value);
    case 'bool': return String(value);
    case 'json': return `JsonPrimitive(${kString(String(value))})`;
    case 'arr': return `listOf(${expr(ref.of, (value as unknown[])[0], models, `${where}[]`)})`;
    case 'map': return `mapOf("k1" to ${expr(ref.of, (value as Record<string, unknown>).k1, models, `${where}{}`)})`;
    case 'named': {
      const info = models.infos.get(ref.name);
      if (info?.kind === 'enum') return `${ref.name}.${constName(String(value))}`;
      if (info?.kind === 'union') return typeof value === 'string' ? `${ref.name}.Text(${kString(value)})` : typeof value === 'boolean' ? `${ref.name}.Bool(${value})` : Number.isInteger(value) ? `${ref.name}.Integer(${value}L)` : `${ref.name}.Decimal(${value})`;
      if (info?.kind !== 'struct') throw new Error(`${where}: no Kotlin type ${ref.name}`);
      const object = value as Record<string, unknown>;
      for (const key of Object.keys(object)) if (!info.props.some((p) => p.json === key)) throw new Error(`${where}: the Kotlin type ${ref.name} has no property for "${key}"`);
      const args = info.props.filter((p) => p.json in object).map((p) => {
        const inner = expr(p.ref, object[p.json], models, `${where}.${p.json}`);
        return `${p.kt} = ${p.kind === 'field' ? `Field.Value(${inner})` : inner}`;
      });
      return `${ref.name}(${args.join(', ')})`;
    }
  }
}

function queryValue(q: QueryArg, schema: Node, contract: Contract, models: Models, op: Operation): { kt: string; text: string } {
  const value = sampleAll(schema, contract);
  return { kt: `${q.kt} = ${expr(q.ref, value, models, `${op.id}.${q.wire}`)}`, text: String(value) };
}

export function wireCalls(contract: Contract, models: Models, header: string): string {
  const lines = [header, '@file:Suppress("unused", "MaxLineLength")', '', 'package ai.ordinatio.sdk', '', 'import kotlinx.serialization.json.JsonPrimitive', '', 'internal class WireCase(', '    val id: String,', '    /** The request model, by its name in the contract (null for a call without a body). */', '    val model: String?,', '    /** What must reach the wire, written from the contract only: path and query as sent, and the JSON body. */', '    val target: String,', '    val body: String?,', '    val run: suspend (OrdinatioClient) -> Unit,', ')', '', 'internal object GeneratedWire {', '    val all: List<WireCase> = listOf('];
  for (const op of contract.operations) {
    const queries = queryArgs(op, models);
    const values = queries.map((q, i) => queryValue(q, op.queryParams[i]!.schema, contract, models, op));
    let path = op.path;
    for (const p of op.pathParams) path = path.replace(`{${p}}`, `${p}1`);
    const target = path + (values.length === 0 ? '' : `?${queries.map((q, i) => `${q.wire}=${values[i]!.text}`).join('&')}`);
    const a = [...op.pathParams.map((p) => `${ident(camel(p))} = "${p}1"`), ...values.map((v) => v.kt)];
    let bodyJSON: string | undefined;
    if (op.bodyRef !== undefined) {
      const sample = sampleAll(contract.schemas[op.bodyRef]!, contract);
      bodyJSON = JSON.stringify(sample);
      a.push(`body = ${expr({ k: 'named', name: op.bodyRef === 'Task' ? 'OrdinatioTask' : op.bodyRef }, sample, models, `${op.id}.body`)}`);
    }
    lines.push(`        WireCase(${kString(op.id)}, ${op.bodyRef === undefined ? 'null' : kString(op.bodyRef)}, ${kString(target)}, ${bodyJSON === undefined ? 'null' : kString(bodyJSON)}) { c -> runCatching { c.${op.id}(${a.join(', ')}) } },`);
  }
  return `${[...lines, '    )', '}'].join('\n')}\n`;
}
