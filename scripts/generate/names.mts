// Names for the Kotlin code: PascalCase and camelCase from the contract's names, with Kotlin's reserved words escaped.

const RESERVED = new Set([
  'as', 'break', 'class', 'continue', 'do', 'else', 'false', 'for', 'fun', 'if', 'in', 'interface', 'is', 'null', 'object', 'package', 'return',
  'super', 'this', 'throw', 'true', 'try', 'typealias', 'typeof', 'val', 'var', 'when', 'while',
]);

function words(text: string): string[] {
  return text
    .replace(/([a-z0-9])([A-Z])/g, '$1 $2')
    .split(/[^A-Za-z0-9]+/)
    .filter((w) => w !== '');
}

function capitalised(word: string): string {
  const base = word === word.toUpperCase() ? word.toLowerCase() : word;
  return base.charAt(0).toUpperCase() + base.slice(1);
}

export function pascal(text: string): string {
  return words(text).map(capitalised).join('');
}

export function camel(text: string): string {
  const ws = words(text);
  if (ws.length === 0) return text;
  return ws
    .map((w, i) => {
      const lower = w === w.toUpperCase() ? w.toLowerCase() : w;
      return i === 0 ? lower.charAt(0).toLowerCase() + lower.slice(1) : lower.charAt(0).toUpperCase() + lower.slice(1);
    })
    .join('');
}

export function lowerFirst(text: string): string {
  return text.charAt(0).toLowerCase() + text.slice(1);
}

/** An identifier that is safe to write: reserved words get backticks, a leading digit gets a prefix. */
export function ident(name: string): string {
  const safe = /^[0-9]/.test(name) ? `v${name}` : name;
  return RESERVED.has(safe) ? `\`${safe}\`` : safe;
}

/** The constant name for an enum value in the contract, e.g. in-progress -> IN_PROGRESS. */
export function constName(value: string): string {
  const base = value.replace(/[^A-Za-z0-9]+/g, '_').replace(/^_+|_+$/g, '').toUpperCase();
  if (base === '') return 'EMPTY';
  return /^[0-9]/.test(base) ? `V_${base}` : base;
}

/** Kotlin names that would hide a standard type for every user of the kit, and what to call them instead. */
export const SCHEMA_RENAMES: Readonly<Record<string, string>> = { Task: 'OrdinatioTask' };

export function schemaName(name: string): string {
  return SCHEMA_RENAMES[name] ?? name;
}

export function kString(text: string): string {
  return `"${text.replace(/\\/g, '\\\\').replace(/"/g, '\\"').replace(/\$/g, '\\$')}"`;
}

export function docLine(text: string): string {
  return text.replace(/\s+/g, ' ').trim().replace(/\*\//g, '* /');
}
