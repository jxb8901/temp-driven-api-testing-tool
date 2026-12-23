const MAX_DIAGNOSTICS = 8;
const MAX_FIELD_CHARS = 400;

type Failure = { code?: unknown; requestId?: unknown; diagnostics?: unknown; diagnosticsTruncated?: unknown; diagnosticsOmitted?: unknown };

function safeText(value: unknown): string | undefined {
  if (typeof value !== 'string' || !value.trim()) return undefined;
  return value.trim().replace(/[\u0000-\u001f\u007f]/g, ' ')
    .replace(/(password|passwd|token|secret|credential)(\s*[:=]\s*)[^\s,}]+/gi, '$1$2[REDACTED]')
    .replace(/(^|[\s=("'`])((?:[A-Za-z]:[\\/]|\\\\|\/)[^\s:]+)/g, '$1[path hidden]')
    .slice(0, MAX_FIELD_CHARS);
}

function safeRelativePath(value: unknown): string | undefined {
  if (typeof value !== 'string' || !value.trim()) return undefined;
  const path = value.trim().replace(/[\u0000-\u001f\u007f]/g, ' ').slice(0, MAX_FIELD_CHARS);
  if (!path || path.startsWith('/') || path.startsWith('\\\\') || /^[A-Za-z]:[\\/]/.test(path)
      || path.split(/[\\/]/).some(part => part === '..')) return undefined;
  return path;
}

function record(value: unknown): Record<string, unknown> | undefined {
  return value && typeof value === 'object' && !Array.isArray(value) ? value as Record<string, unknown> : undefined;
}

function coordinate(value: unknown): number | undefined {
  return typeof value === 'number' && Number.isInteger(value) && value > 0 ? value : undefined;
}

export function apiDiagnosticSummary(error: unknown, fallback: string): string {
  const failure = record(error) as Failure | undefined;
  if (!failure) return fallback;
  // Keep the established status-specific UX and expose only the separately
  // sanitized structured diagnostics; raw server messages are not user copy.
  const base = fallback;
  const diagnostics = Array.isArray(failure.diagnostics) ? failure.diagnostics : [];
  const lines = diagnostics.slice(0, MAX_DIAGNOSTICS).flatMap(raw => {
    const item = record(raw);
    if (!item) return [];
    if (item.code === 'ATT-DIAGNOSTICS-TRUNCATED') return [];
    const code = safeText(item.code);
    const severity = safeText(item.severity);
    const summary = safeText(item.summary) || safeText(item.message);
    const detail = safeText(item.detail);
    const file = safeRelativePath(item.sourceFile) || safeRelativePath(item.file);
    const line = coordinate(item.line);
    const column = coordinate(item.sourceColumn) || coordinate(item.column);
    const endLine = coordinate(item.endLine);
    const endColumn = coordinate(item.endColumn);
    let location = file || '';
    if (line) location += `:${line}${column ? `:${column}` : ''}`;
    if (endLine) location += `–${endLine}${endColumn ? `:${endColumn}` : ''}`;
    const suggestion = safeText(item.suggestion);
    const text = [[severity, code].filter(Boolean).join(' '), summary, detail, location, suggestion ? `Suggestion: ${suggestion}` : undefined]
      .filter(Boolean).join(' · ');
    return text ? [text] : [];
  });
  const marker = diagnostics.map(record).find(item => item?.code === 'ATT-DIAGNOSTICS-TRUNCATED');
  const omitted = Math.max(0, Number(failure.diagnosticsOmitted || (marker?.omittedCount as number) || 0));
  if ((failure.diagnosticsTruncated === true || marker) && omitted > 0) lines.push(`${omitted} additional diagnostics omitted`);
  const code = safeText(failure.code);
  if (code && !lines.some(line => line.startsWith(`${code} ·`) || line === code)) lines.unshift(code);
  const requestId = safeText(failure.requestId);
  return [base, ...lines, requestId ? `Request ID: ${requestId}` : undefined].filter(Boolean).join(' — ');
}
