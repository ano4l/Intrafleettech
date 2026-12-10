/// <reference types="vite/client" />

interface ImportMetaEnv {
  /** Where the API is, when it is not on the page's own origin. Empty: same origin (and the dev proxy). */
  readonly VITE_API_BASE_URL?: string;
  /** Map tile URL template of the provider chosen for production, e.g. https://…/{z}/{x}/{y}.png?key=… */
  readonly VITE_MAP_TILE_URL?: string;
  /** Attribution HTML the tile provider requires. */
  readonly VITE_MAP_TILE_ATTRIBUTION?: string;
}

interface ImportMeta {
  readonly env: ImportMetaEnv;
}
