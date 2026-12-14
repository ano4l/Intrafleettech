import { defineConfig, devices } from '@playwright/test';
import { apiPort, webPort } from './e2e/support';

// Browser tests against the built frontend and a throwaway stack (see e2e/stack.mjs):
//   npm run e2e:up      once; builds and starts the stack
//   npm run e2e         builds the frontend, serves it and runs the tests
//   npm run e2e:down    removes the stack
const port = webPort();

export default defineConfig({
  testDir: 'e2e',
  // One at a time, in file order, and never again: the server allows ten sign-ins a minute from one address, and the
  // staff walkthrough is one story told in steps.
  fullyParallel: false,
  workers: 1,
  retries: 0,
  forbidOnly: !!process.env.CI,
  timeout: 60_000,
  expect: { timeout: 10_000 },
  // No HTML report: it lists every step with what was typed.
  reporter: process.env.CI ? [['list'], ['github']] : 'list',
  use: {
    baseURL: `http://localhost:${port}`,
    // No traces: a trace records what was typed, sign-ins included. A screenshot shows password fields as dots.
    trace: 'off',
    screenshot: 'only-on-failure',
    timezoneId: 'Africa/Harare',
    locale: 'en-GB',
  },
  projects: [{ name: 'chromium', use: { ...devices['Desktop Chrome'], viewport: { width: 1440, height: 900 } } }],
  webServer: {
    // The production bundle, served by Vite's preview server, which passes /api on like the development server.
    command: `npm run build && npm run preview -- --port ${port} --strictPort`,
    url: `http://localhost:${port}`,
    reuseExistingServer: !process.env.CI,
    timeout: 180_000,
    env: { VITE_DEV_API: `http://127.0.0.1:${apiPort()}` },
  },
});
