import { existsSync, readFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { expect, test as base, type Browser, type BrowserContext, type Page, type TestInfo } from '@playwright/test';

const deploy = resolve(dirname(fileURLToPath(import.meta.url)), '..', '..', 'deploy');

function readEnv(name: string): Record<string, string> {
  const file = join(deploy, name);
  if (!existsSync(file)) throw new Error(`deploy/${name} is missing: start the browser-test stack first with "npm run e2e:up".`);
  return Object.fromEntries(readFileSync(file, 'utf8').split(/\r?\n/)
    .filter(line => line.includes('=') && !line.trimStart().startsWith('#'))
    .map(line => [line.slice(0, line.indexOf('=')).trim(), line.slice(line.indexOf('=') + 1).trim()]));
}

export type SignIn = { email: string; password: string };

/** The port the throwaway stack's API is published on, and the one its application expects the frontend on. */
export const apiPort = () => readEnv('.env.e2e').IFT_APP_PORT;
export const webPort = () => Number(readEnv('.env.e2e').IFT_E2E_WEB_PORT);

/** Sign-ins of the throwaway stack: its staff account and the two demonstration clients of deploy/seed-demo.py. */
export function accounts() {
  const stack = readEnv('.env.e2e');
  const demo = readEnv('.env.e2e.demo');
  const of = (key: string): SignIn => ({ email: demo[`${key}_EMAIL`], password: demo[`${key}_PASSWORD`] });
  return {
    staff: { email: stack.IFT_ADMIN_EMAIL, password: stack.IFT_ADMIN_PASSWORD } satisfies SignIn,
    zambeziAdmin: of('DEMO_CLIENT1_ADMIN'),
    zambeziViewer: of('DEMO_CLIENT1_VIEWER'),
    limpopoAdmin: of('DEMO_CLIENT2_ADMIN'),
  };
}

/** The registrations deploy/seed-demo.py gives each demonstration client. */
export const ZAMBEZI_VEHICLES = ['AFH 4821', 'AFH 4822', 'AEX 1930'];
export const LIMPOPO_VEHICLES = ['AGB 7705', 'AGB 7706'];

/**
 * Nothing outside the machine is asked for: map tiles would otherwise come from the public OpenStreetMap servers,
 * which the tests must neither depend on nor load.
 */
const localOnly = (context: BrowserContext) =>
  context.route(url => !['localhost', '127.0.0.1'].includes(url.hostname), route => route.abort());

export const test = base.extend({
  context: async ({ context }, use) => {
    await localOnly(context);
    await use(context);
  },
});
export { expect };

/** A page of its own, for a story that runs over several tests or needs a second person signed in. */
export async function openPage(browser: Browser, testInfo: TestInfo): Promise<Page> {
  const { baseURL, viewport, timezoneId, locale } = testInfo.project.use;
  const context = await browser.newContext({ baseURL, viewport, timezoneId, locale });
  await localOnly(context);
  return context.newPage();
}

/**
 * Keeps a picture of the page when IFT_E2E_SHOTS names a folder, for looking the screens over after a run.
 * Does nothing otherwise.
 */
export async function shot(page: Page, name: string) {
  const folder = process.env.IFT_E2E_SHOTS;
  if (folder) await page.screenshot({ path: join(folder, `${name}.png`), fullPage: true });
}

/**
 * The server allows ten sign-ins a minute from one address, counted per clock minute. One run stays under that; a
 * second run straight after the first may not, so a refusal for that reason waits for the next minute, once.
 */
async function nextMinute(page: Page) {
  const wait = 60_000 - (Date.now() % 60_000) + 2_000;
  test.setTimeout(test.info().timeout + wait);
  await page.waitForTimeout(wait);
}

/** Signs in through the sign-in page and returns the access token the page was given, for direct API checks. */
export async function signIn(page: Page, who: SignIn): Promise<string> {
  await page.goto('/');
  await page.getByLabel('E-mail address').fill(who.email);
  await page.getByLabel('Password').fill(who.password);
  const submit = async () => (await Promise.all([
    page.waitForResponse(answer => answer.url().endsWith('/api/v1/auth/login')),
    page.getByRole('button', { name: 'Sign in' }).click(),
  ]))[0];
  let response = await submit();
  if (response.status() === 429) {
    await nextMinute(page);
    response = await submit();
  }
  expect(response.status(), 'the sign-in was refused').toBe(200);
  await expect(page.getByLabel('Primary navigation')).toBeVisible();
  return (await response.json()).accessToken as string;
}

/** Signs in without a page and returns the access token. */
export async function apiSignIn(page: Page, who: SignIn): Promise<string> {
  let response = await page.request.post('/api/v1/auth/login', { data: who });
  if (response.status() === 429) {
    await nextMinute(page);
    response = await page.request.post('/api/v1/auth/login', { data: who });
  }
  expect(response.status(), 'the sign-in was refused').toBe(200);
  return (await response.json()).accessToken as string;
}

/** A made-up IMEI with a valid check digit; the API refuses any other. */
export function newImei(): string {
  const body = '35630704' + String(Math.floor(Math.random() * 1_000_000)).padStart(6, '0');
  let sum = 0;
  for (let index = 0; index < body.length; index++) {
    let digit = Number(body[index]);
    if (index % 2 === 1) {
      digit *= 2;
      if (digit > 9) digit -= 9;
    }
    sum += digit;
  }
  return body + String((10 - (sum % 10)) % 10);
}
