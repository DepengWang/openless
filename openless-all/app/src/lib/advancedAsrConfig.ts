// Advanced configuration for the generic OpenAI-compatible ASR (openai-compatible), ZenMux (zenmux)
// and Volcengine (volcengine: enableDdc / enableNonstream).
// JSON shape matches the backend's coordinator.rs::AdvancedAsrConfig:
// {"verboseJson": bool, "chunkDurationMs": number|null, "enableItn": bool}.
// Parsing matches the backend: missing/invalid values always fall back to conservative defaults
// (no response_format, no chunking, enable_itn on by default).

export interface AdvancedAsrConfig {
  verboseJson: boolean;
  chunkDurationMs: number | null;
  enableItn: boolean;
  enableDdc: boolean;
  enableNonstream: boolean;
}

const DEFAULT_CONFIG: AdvancedAsrConfig = {
  verboseJson: false,
  chunkDurationMs: null,
  enableItn: true,
  enableDdc: false,
  enableNonstream: false,
};

function parseConfigRecord(raw: string | null): Record<string, unknown> | null {
  if (!raw) return null;
  try {
    const value: unknown = JSON.parse(raw);
    return value && typeof value === 'object' && !Array.isArray(value)
      ? (value as Record<string, unknown>)
      : null;
  } catch {
    return null;
  }
}

export function parseAdvancedAsrConfig(raw: string | null): AdvancedAsrConfig {
  const record = parseConfigRecord(raw);
  if (!record) return { ...DEFAULT_CONFIG };
  const rawMs = record.chunkDurationMs;
  const chunkDurationMs =
    typeof rawMs === 'number' && Number.isFinite(rawMs) && rawMs > 0 ? Math.floor(rawMs) : null;
  return {
    verboseJson: record.verboseJson === true,
    chunkDurationMs,
    // Missing / non-bool falls back to enabled by default (matches the backend's parse_advanced_asr_config).
    enableItn: record.enableItn !== false,
    enableDdc: record.enableDdc === true,
    enableNonstream: record.enableNonstream === true,
  };
}

export function serializeAdvancedAsrConfig(
  config: AdvancedAsrConfig,
  previousRaw: string | null = null,
): string {
  return JSON.stringify({ ...parseConfigRecord(previousRaw), ...config });
}
