import react from '@vitejs/plugin-react';
import { defineConfig, loadEnv } from 'vite';

// In development the browser talks to the Vite server only; /api is passed on to the backend, so there is no
// cross-origin request and no CORS set-up. If the backend is not on localhost:8080, set VITE_DEV_API in the
// environment or in frontend/.env.development.local (ignored by git).
export default defineConfig(({ mode }) => {
  const backend = loadEnv(mode, process.cwd(), 'VITE_').VITE_DEV_API ?? 'http://localhost:8080';
  return {
    plugins: [react()],
    server: {
      port: 5173,
      proxy: {
        // The live stream is a long response: no proxy time-out, and nothing may buffer it.
        '/api': { target: backend, changeOrigin: true, timeout: 0, proxyTimeout: 0 },
      },
    },
  };
});
