import type { JsonValue } from './types';

export type ManifestView = 'source' | 'declared' | 'effective' | 'compare';
export interface ManifestField { value: JsonValue; origin: string; authoredPath: string; masked?: boolean; state?: string }
export interface ManifestProjection {
  packageId: string;
  manifestDigest: string;
  present: boolean;
  environment?: string;
  environmentOrigin?: string;
  configurationIdentity?: string;
  declared?: JsonValue;
  fields?: Record<string, ManifestField>;
  globalFields?: Record<string, ManifestField>;
  available?: boolean;
  text?: string;
  redacted?: boolean;
  reason?: string;
  diagnostics?: string[];
}
export interface PackageManifestApi {
  getPackageManifest(packageId: string, view: ManifestView, environment?: string, signal?: AbortSignal, refresh?: boolean): Promise<ManifestProjection>;
}
