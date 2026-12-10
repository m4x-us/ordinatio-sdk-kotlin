// Turns the contract's schemas into Kotlin types: data classes for objects, tolerant enum classes for answer values, strict enums for request values, and unions with their own decoders. Answers are tolerant and requests are strict.
import { type Contract, type Node, refName } from './contract.mts';
import { constName, ident, lowerFirst, pascal, schemaName, kString } from './names.mts';

export type Pos = 'request' | 'answer';

export type Ref =
  | { k: 'str' | 'int' | 'dbl' | 'bool' | 'json' }
  | { k: 'named'; name: string }
  | { k: 'arr' | 'map'; of: Ref };

/** How a property is written. `plain` is T; `optional` is T? with a default of null (a missing key); `nullable` is T? with no default, sent as null when null; `field` is Field<T> (absent, null or a value). */
export type PropKind = 'plain' | 'optional' | 'nullable' | 'field';

export interface Prop {
  json: string;
  kt: string;
  ref: Ref;
  kind: PropKind;
}

export type Info =
  | { kind: 'struct'; name: string; pos: Pos; props: Prop[] }
  | { kind: 'enum'; name: string; pos: Pos; cases: string[] }
  | { kind: 'union'; name: string; pos: Pos };

export interface Ctx {
  pos: Pos;
  hint: string[];
  owner: string;
  nested: string[][];
  used: Set<string>;
  item?: boolean;
}

const RESERVED_NESTED = new Set([
  'Error', 'Result', 'Pair', 'Triple', 'Unit', 'Any', 'Nothing', 'String', 'Int', 'Long', 'Boolean', 'Double', 'Float', 'Number', 'Char', 'List', 'Map', 'Set',
  'Array', 'Exception', 'Throwable', 'Enum', 'Sequence', 'Iterable', 'Collection', 'Comparable', 'Field', 'Json', 'JsonElement', 'JsonObject', 'JsonArray', 'JsonNull',
  'JsonPrimitive', 'Companion',
]);
/** Hints that start with an operation id are query values; schema uses are preferred when naming. */
const isOperationHint = (hint: string): boolean => /^(Get|Post|Patch|Put|Delete)[A-Z]/.test(hint);
const NAME_OVERRIDES: Record<string, string> = { 'ApiError.error.code': 'ApiErrorCode', 'PipelineCreate.stages.outcome': 'StageOutcome' };

/** A property with one of these names holds a secret (a signing secret, a token, a password, a key): the type prints it as *** and never shows it in a log. */
export const SECRET_NAME = /^(secret|signing_secret|client_secret|token|access_token|refresh_token|id_token|password|passwd|api_key|apikey|private_key|authorization)$/i;

export function typeText(ref: Ref): string {
  switch (ref.k) {
    case 'str': return 'String';
    case 'int': return 'Long';
    case 'dbl': return 'Double';
    case 'bool': return 'Boolean';
    case 'json': return 'JsonElement';
    case 'named': return ref.name;
    case 'arr': return `List<${typeText(ref.of)}>`;
    case 'map': return `Map<String, ${typeText(ref.of)}>`;
  }
}

const isNull = (v: Node): boolean => v.type === 'null' && Object.keys(v).length === 1;

/** A schema that may also be null: the schema without the null, and whether null was allowed. A union of several kinds plus null keeps its null as one of its kinds. */
export function splitNullable(node: Node): { inner: Node; nullable: boolean } {
  if (node.properties !== undefined || !Array.isArray(node.anyOf)) return { inner: node, nullable: false };
  const rest = node.anyOf.filter((v: Node) => !isNull(v));
  if (rest.length === node.anyOf.length) return { inner: node, nullable: false };
  return rest.length === 1 ? { inner: rest[0], nullable: true } : { inner: node, nullable: false };
}

export class Models {
  readonly top = new Map<string, string[]>();
  readonly infos = new Map<string, Info>();
  /** The properties that print as ***, as "Type.property" (the generator lists them). */
  readonly masked: string[] = [];
  private readonly enums = new Map<string, { token: string; pos: Pos; values: string[]; hints: string[] }>();
  private readonly prims = new Map<string, string>();

  readonly contract: Contract;

  constructor(contract: Contract) {
    this.contract = contract;
  }

  posOf(name: string): Pos {
    const request = this.contract.requestSchemas.has(name);
    if (request && this.contract.answerSchemas.has(name)) throw new Error(`${name} is used by a request and by an answer: not supported`);
    return request ? 'request' : 'answer';
  }

  build(): void {
    const names = Object.keys(this.contract.schemas).sort();
    for (const name of names) if (this.contract.schemas[name]!.properties !== undefined) this.declareStruct(name);
    for (const name of names) if (this.contract.schemas[name]!.properties === undefined) this.declareUnion(name);
  }

  private declareStruct(name: string): void {
    const kt = schemaName(name);
    this.top.set(kt, this.structLines(kt, kt, this.contract.schemas[name]!, this.posOf(name), [name]));
  }

  refFor(node: Node, ctx: Ctx): Ref {
    if (node.$ref !== undefined) return { k: 'named', name: schemaName(refName(node.$ref)) };
    if (Array.isArray(node.enum) && node.type === 'string') return { k: 'named', name: this.enumFor(node.enum, ctx) };
    if (node.const !== undefined) return { k: typeof node.const === 'boolean' ? 'bool' : 'str' };
    if (node.properties !== undefined) return { k: 'named', name: this.nestedStruct(node, ctx) };
    if (Array.isArray(node.anyOf)) return { k: 'named', name: this.primUnion(node.anyOf) };
    switch (node.type) {
      case 'string': return { k: 'str' };
      case 'integer': return { k: 'int' };
      case 'number': return { k: 'dbl' };
      case 'boolean': return { k: 'bool' };
      case 'array': return { k: 'arr', of: this.refFor(node.items ?? {}, { ...ctx, item: true }) };
      case 'object': return { k: 'map', of: this.refFor(node.additionalProperties === undefined || node.additionalProperties === false ? {} : node.additionalProperties, ctx) };
      case undefined: return { k: 'json' };
    }
    throw new Error(`Cannot map ${JSON.stringify(node).slice(0, 120)}`);
  }

  private nestedStruct(node: Node, ctx: Ctx): string {
    const word = pascal(ctx.hint[ctx.hint.length - 1]!);
    // A nested type must not hide a standard type (Result, List, ...) inside its parent.
    const base = (RESERVED_NESTED.has(word) ? `${word}Body` : word) + (ctx.item === true ? 'Item' : '');
    let local = base;
    for (let n = 2; ctx.used.has(local); n += 1) local = `${base}${n}`;
    ctx.used.add(local);
    const qual = `${ctx.owner}.${local}`;
    ctx.nested.push(this.structLines(qual, local, node, ctx.pos, ctx.hint));
    return qual;
  }

  /** A placeholder for the enum; `finalize` gives it a readable name once every use is known. */
  private enumFor(values: string[], ctx: Ctx): string {
    const key = `${ctx.pos}|${values.join('\u0000')}`;
    const hint = ctx.hint.join('.');
    const known = this.enums.get(key);
    if (known !== undefined) {
      known.hints.push(hint);
      return known.token;
    }
    const token = `⟦E${this.enums.size}⟧`;
    const cases = values.map(constName);
    if (new Set(cases).size !== cases.length) throw new Error(`Enum ${hint} has two values with the same constant name`);
    this.enums.set(key, { token, pos: ctx.pos, values, hints: [hint] });
    this.infos.set(token, { kind: 'enum', name: token, pos: ctx.pos, cases: values });
    return token;
  }

  /** Names every enum after the schema that first uses it (e.g. TaskUpdateStatus). A query-only enum shared by several operations is named after its property (ListSort). Returns a function that swaps the placeholders in generated text. */
  finalize(): (text: string) => string {
    const taken = new Set<string>(this.top.keys());
    const names = new Map<string, string>();
    for (const d of this.enums.values()) {
      const hints = [...new Set(d.hints)].sort((a, b) => Number(isOperationHint(a)) - Number(isOperationHint(b)) || a.localeCompare(b));
      let name = NAME_OVERRIDES[hints[0]!] ?? hints[0]!.split('.').map(pascal).join('');
      if (NAME_OVERRIDES[hints[0]!] === undefined && hints.every(isOperationHint) && hints.length > 1) name = `List${pascal(hints[0]!.split('.').pop()!)}`;
      for (let n = 2; taken.has(name); n += 1) name = `${name.replace(/\d+$/, '')}${n}`;
      taken.add(name);
      names.set(d.token, name);
      this.top.set(name, d.pos === 'request' ? strictEnum(name, d.values) : tolerantEnum(name, d.values));
      this.infos.set(name, { kind: 'enum', name, pos: d.pos, cases: d.values });
    }
    return (text: string): string => {
      let out = text;
      for (const [token, name] of names) out = out.split(token).join(name);
      if (out.includes('⟦')) throw new Error('An enum placeholder was left in the generated text');
      return out;
    };
  }

  private primUnion(variants: Node[]): string {
    const kinds = variants.map((v) => (isNull(v) ? 'null' : v.type as string)).sort();
    const key = kinds.join('|');
    const known = this.prims.get(key);
    if (known !== undefined) return known;
    const name = key === 'boolean|null|number|string' ? 'FieldValue' : kinds.map(pascal).join('Or');
    if (kinds.some((k) => !['string', 'integer', 'number', 'boolean', 'null'].includes(k))) throw new Error(`A union of ${key} is not a plain value union`);
    this.prims.set(key, name);
    this.infos.set(name, { kind: 'union', name, pos: 'answer' });
    this.top.set(name, primUnionLines(name, kinds));
    return name;
  }

  private props(qual: string, node: Node, pos: Pos, hint: string[], nested: string[][], used: Set<string>): Prop[] {
    const required = new Set<string>(node.required ?? []);
    return Object.entries<Node>(node.properties).map(([json, sub]) => {
      const { inner, nullable } = splitNullable(sub);
      const ref = this.refFor(inner, { pos, hint: [...hint, json], owner: qual, nested, used });
      const isRequired = required.has(json);
      let kind: PropKind;
      if (pos === 'answer') kind = isRequired && !nullable ? 'plain' : 'optional';
      else if (isRequired) kind = nullable ? 'nullable' : 'plain';
      else kind = nullable ? 'field' : 'optional';
      return { json, kt: ident(lowerFirst(pascal(json))), ref, kind };
    });
  }

  /** The Kotlin expression that writes `expr` (of type `ref`) as a JsonElement. */
  enc(ref: Ref, expr: string, depth = 0): string {
    switch (ref.k) {
      case 'str': case 'int': case 'dbl': case 'bool': return `JsonPrimitive(${expr})`;
      case 'json': return expr;
      case 'arr': return `JsonArray(${expr}.map { e${depth} -> ${this.enc(ref.of, `e${depth}`, depth + 1)} })`;
      case 'map': return `JsonObject(${expr}.mapValues { e${depth} -> ${this.enc(ref.of, `e${depth}.value`, depth + 1)} })`;
      case 'named': {
        const info = this.infos.get(ref.name);
        if (info?.kind === 'enum') return `JsonPrimitive(${expr}.wire)`;
        return `${expr}.toJson()`;
      }
    }
  }

  structLines(qual: string, local: string, node: Node, pos: Pos, hint: string[]): string[] {
    const nested: string[][] = [];
    const props = this.props(qual, node, pos, hint, nested, new Set());
    this.infos.set(qual, { kind: 'struct', name: qual, pos, props });
    const answer = pos === 'answer';
    const lines: string[] = [];
    if (answer) lines.push('@Serializable');
    lines.push(`public data class ${local}(`);
    for (const p of props) {
      const serial = p.kt.replace(/`/g, '') === p.json ? '' : `@SerialName(${kString(p.json)}) `;
      const def = p.kind === 'plain' || p.kind === 'nullable' ? '' : p.kind === 'field' ? ' = Field.Absent' : ' = null';
      lines.push(`    ${answer ? serial : ''}public val ${p.kt}: ${propType(p)}${def},`);
    }
    lines.push(') {');
    const body: string[][] = nested.map((n) => n.map((l) => (l === '' ? l : `    ${l}`)));
    const secrets = props.filter((p) => SECRET_NAME.test(p.json));
    if (secrets.length > 0) {
      for (const p of secrets) this.masked.push(`${qual}.${p.json}`);
      const shown = props.map((p) => (secrets.includes(p) ? `${p.kt.replace(/`/g, '')}=${p.kind === 'plain' ? '***' : `\${if (${p.kt} == null) "null" else "***"}`}` : `${p.kt.replace(/`/g, '')}=\${${p.kt}}`));
      body.push(['    /** The text of this value. A secret prints as *** so a log or a debugger never holds it. */', `    override fun toString(): String = "${local}(${shown.join(', ')})"`]);
    }
    if (!answer) {
      const write = ['    /** This body as JSON, with a key left out for every `Field.Absent` and every unset optional value. */', '    public fun toJson(): JsonObject = buildJsonObject {'];
      for (const p of props) {
        const key = kString(p.json);
        if (p.kind === 'plain') write.push(`        put(${key}, ${this.enc(p.ref, p.kt)})`);
        else if (p.kind === 'nullable') write.push(`        put(${key}, ${p.kt}?.let { v -> ${this.enc(p.ref, 'v')} } ?: JsonNull)`);
        else if (p.kind === 'optional') write.push(`        ${p.kt}?.let { v -> put(${key}, ${this.enc(p.ref, 'v')}) }`);
        else write.push(`        when (val f = ${p.kt}) {`, '            is Field.Absent -> Unit', `            is Field.Null -> put(${key}, JsonNull)`, `            is Field.Value -> put(${key}, ${this.enc(p.ref, 'f.value')})`, '        }');
      }
      write.push('    }');
      body.push(write);
    }
    body.forEach((block, i) => lines.push(...(i === 0 ? [] : ['']), ...block));
    lines.push('}');
    return lines;
  }

  private declareUnion(name: string): void {
    const kt = schemaName(name);
    const node = this.contract.schemas[name]!;
    const variants: Node[] = node.anyOf;
    const envelope = variants.every((v) => v.properties?.data !== undefined && Object.keys(v.properties).length === 1);
    this.infos.set(kt, { kind: 'union', name: kt, pos: this.posOf(name) });
    this.top.set(kt, envelope ? this.envelopeUnion(kt, variants) : this.discriminatedUnion(kt, variants, this.posOf(name)));
  }

  private envelopeUnion(name: string, variants: Node[]): string[] {
    const cases = variants.map((v) => {
      const ref = v.properties.data.$ref as string;
      return { label: `${pascal(refName(ref))}Case`, type: schemaName(refName(ref)) };
    });
    const hasId = cases.every((c) => {
      const info = this.infos.get(c.type);
      return info?.kind === 'struct' && info.props.some((p) => p.json === 'id' && p.kind === 'plain' && p.ref.k === 'str');
    });
    const lines = [`@Serializable(with = ${name}Serializer::class)`, `public sealed interface ${name} {`];
    if (hasId) lines.push('    /** The id of the record, whichever form the server answered with. */', '    public val id: String', '');
    for (const c of cases) {
      lines.push(`    /** The answer with the full record (or the form named ${c.type}). */`, `    public data class ${c.label}(public val data: ${c.type}) : ${name} {`);
      if (hasId) lines.push('        override val id: String get() = data.id');
      lines.push('    }', '');
    }
    lines.pop();
    lines.push('}', '', `internal object ${name}Serializer : KSerializer<${name}> {`, `    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("ai.ordinatio.sdk.${name}")`, '', `    override fun deserialize(decoder: Decoder): ${name} {`, '        val input = decoder as? JsonDecoder ?: throw SerializationException("This answer can be read from JSON only.")', '        val root = input.decodeJsonElement() as? JsonObject ?: throw SerializationException("The answer is not a JSON object.")', '        val data = root["data"] ?: throw SerializationException("The answer has no \\"data\\".")');
    cases.forEach((c, i) => {
      if (i < cases.length - 1) lines.push(`        runCatching { input.json.decodeFromJsonElement(${c.type}.serializer(), data) }.getOrNull()?.let { return ${name}.${c.label}(it) }`);
      else lines.push(`        return ${name}.${c.label}(input.json.decodeFromJsonElement(${c.type}.serializer(), data))`);
    });
    lines.push('    }', '', `    override fun serialize(encoder: Encoder, value: ${name}): Unit = throw SerializationException("An answer is never written.")`, '}');
    return lines;
  }

  private discriminatedUnion(name: string, variants: Node[], pos: Pos): string[] {
    const tag = (v: Node): string => v.properties?.type?.const as string;
    if (!variants.every((v) => typeof tag(v) === 'string')) throw new Error(`${name}: the variants have no "type" constant`);
    const nested: string[][] = [];
    const cases = variants.map((v) => {
      const local = `${pascal(tag(v))}Item`;
      nested.push(this.structLines(`${name}.${local}`, local, v, pos, [name, tag(v)]));
      return { tag: tag(v), local, label: `${pascal(tag(v))}Case` };
    });
    const lines = [`@Serializable(with = ${name}Serializer::class)`, `public sealed interface ${name} {`];
    for (const c of cases) lines.push(`    public data class ${c.label}(public val item: ${c.local}) : ${name}`);
    lines.push('', '    /** A kind of item this version of the kit does not know. The whole item is kept. */', `    public data class UnknownCase(public val raw: JsonElement) : ${name}`);
    for (const n of nested) lines.push('', ...n.map((l) => (l === '' ? l : `    ${l}`)));
    lines.push('}', '', `internal object ${name}Serializer : KSerializer<${name}> {`, `    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("ai.ordinatio.sdk.${name}")`, '', `    override fun deserialize(decoder: Decoder): ${name} {`, '        val input = decoder as? JsonDecoder ?: throw SerializationException("This answer can be read from JSON only.")', '        val raw = input.decodeJsonElement()', '        return when ((raw as? JsonObject)?.get("type")?.let { it as? JsonPrimitive }?.takeIf { it.isString }?.content) {');
    for (const c of cases) lines.push(`            ${kString(c.tag)} -> ${name}.${c.label}(input.json.decodeFromJsonElement(${name}.${c.local}.serializer(), raw))`);
    lines.push(`            else -> ${name}.UnknownCase(raw)`, '        }', '    }', '', `    override fun serialize(encoder: Encoder, value: ${name}): Unit = throw SerializationException("An answer is never written.")`, '}');
    return lines;
  }
}

export function propType(p: Prop): string {
  const t = typeText(p.ref);
  return p.kind === 'plain' ? t : p.kind === 'field' ? `Field<${t}>` : `${t}?`;
}

function strictEnum(name: string, values: string[]): string[] {
  return [`public enum class ${name}(public val wire: String) {`, ...values.map((v, i) => `    ${constName(v)}(${kString(v)})${i === values.length - 1 ? ';' : ','}`), '}'];
}

function tolerantEnum(name: string, values: string[]): string[] {
  const consts = values.map(constName);
  return [
    `@Serializable(with = ${name}Serializer::class)`,
    `public class ${name} private constructor(public val rawValue: String) {`,
    '    /** True for a value this version of the kit knows. */',
    '    public val isKnown: Boolean get() = values.any { it.rawValue == rawValue }',
    '',
    '    override fun equals(other: Any?): Boolean = other is ' + `${name} && other.rawValue == rawValue`,
    '',
    '    override fun hashCode(): Int = rawValue.hashCode()',
    '',
    '    override fun toString(): String = rawValue',
    '',
    '    public companion object {',
    ...consts.map((c, i) => `        public val ${c}: ${name} = ${name}(${kString(values[i]!)})`),
    '',
    '        /** Every value this version of the kit knows. */',
    `        public val values: List<${name}> = listOf(${consts.join(', ')})`,
    '',
    '        /** The value for this text: a known one, or a new one that keeps the text (a value from a newer server). */',
    `        public fun of(rawValue: String): ${name} = values.firstOrNull { it.rawValue == rawValue } ?: ${name}(rawValue)`,
    '    }',
    '}',
    '',
    `internal object ${name}Serializer : KSerializer<${name}> {`,
    `    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("ai.ordinatio.sdk.${name}", PrimitiveKind.STRING)`,
    `    override fun deserialize(decoder: Decoder): ${name} = ${name}.of(decoder.decodeString())`,
    `    override fun serialize(encoder: Encoder, value: ${name}): Unit = encoder.encodeString(value.rawValue)`,
    '}',
  ];
}

function primUnionLines(name: string, kinds: string[]): string[] {
  const order = ['null', 'boolean', 'integer', 'number', 'string'].filter((k) => kinds.includes(k));
  const caseLine: Record<string, string> = {
    null: `    public data object Null : ${name}`,
    boolean: `    public data class Bool(public val value: Boolean) : ${name}`,
    integer: `    public data class Integer(public val value: Long) : ${name}`,
    number: `    public data class Decimal(public val value: Double) : ${name}`,
    string: `    public data class Text(public val value: String) : ${name}`,
  };
  const toJson: Record<string, string> = {
    null: `        ${name}.Null -> JsonNull`,
    boolean: `        is ${name}.Bool -> JsonPrimitive(self.value)`,
    integer: `        is ${name}.Integer -> JsonPrimitive(self.value)`,
    number: `        is ${name}.Decimal -> JsonPrimitive(self.value)`,
    string: `        is ${name}.Text -> JsonPrimitive(self.value)`,
  };
  const lines = [`@Serializable(with = ${name}Serializer::class)`, `public sealed interface ${name} {`, ...order.map((k) => caseLine[k]!), '', '    /** This value as JSON. */', '    public fun toJson(): JsonElement = when (val self = this) {', ...order.map((k) => toJson[k]!), '    }', '}', ''];
  lines.push(`internal object ${name}Serializer : KSerializer<${name}> {`, `    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("ai.ordinatio.sdk.${name}")`, '', `    override fun deserialize(decoder: Decoder): ${name} {`, '        val input = decoder as? JsonDecoder ?: throw SerializationException("This answer can be read from JSON only.")', '        val raw = input.decodeJsonElement() as? JsonPrimitive ?: throw SerializationException("Not one of the expected kinds of value.")', '        return when {');
  if (kinds.includes('null')) lines.push(`            raw is JsonNull -> ${name}.Null`);
  if (kinds.includes('string')) lines.push(`            raw.isString -> ${name}.Text(raw.content)`);
  if (kinds.includes('boolean')) lines.push(`            raw.booleanOrNull != null -> ${name}.Bool(raw.boolean)`);
  if (kinds.includes('integer')) lines.push(`            raw.longOrNull != null -> ${name}.Integer(raw.long)`);
  if (kinds.includes('number')) lines.push(`            raw.doubleOrNull != null -> ${name}.Decimal(raw.double)`);
  lines.push('            else -> throw SerializationException("Not one of the expected kinds of value.")', '        }', '    }', '', `    override fun serialize(encoder: Encoder, value: ${name}): Unit = throw SerializationException("An answer is never written.")`, '}');
  return lines;
}
