import { randomBytes } from 'node:crypto';
import type { Browser, Locator, Page } from '@playwright/test';
import { accounts, expect, newImei, openPage, shot, signIn, test } from './support';

// The staff side as it is used to set a client up, told as one story: a client with a vehicle and a user, a tracker
// taken from stock onto the vehicle, a command, and the tracker retired again. Then the new client's administrator
// signs in, archives the vehicle and changes their own password. Each test continues where the one before stopped.
test.describe.configure({ mode: 'serial' });

const run = Date.now().toString(36).toUpperCase();
const clientName = `E2E Transport ${run}`;
const regNo = `E2E ${run.slice(-5)}`;
const imei = newImei();
const clientAdmin = { email: `admin-${run.toLowerCase()}@e2e.test`, password: randomBytes(12).toString('hex') };
const newPassword = randomBytes(12).toString('hex');

let page: Page;

/** A panel of a page, found by its title. */
const panel = (on: Page, title: string | RegExp): Locator => on.locator('article.panel', { has: on.getByRole('heading', { level: 2, name: title }) });

test.beforeAll(async ({ browser }: { browser: Browser }, testInfo) => {
  page = await openPage(browser, testInfo);
});
test.afterAll(async () => {
  await page.context().close();
});

test('staff sign in and see the clients', async () => {
  await signIn(page, accounts().staff);
  await expect(page.getByRole('heading', { level: 1, name: 'Clients' })).toBeVisible();
  const clients = page.getByRole('table', { name: 'Clients' });
  await expect(clients.getByRole('row', { name: /Zambezi Haulage \(demo\).*Active/ })).toBeVisible();
  await expect(clients.getByRole('row', { name: /Limpopo Freight \(demo\).*Active/ })).toBeVisible();
  await expect(clients.getByRole('row', { name: /Internal stock/ })).toBeVisible();
  // Staff have no fleet of their own: no live stream, no client pages.
  await expect(page.getByRole('button', { name: 'Live fleet' })).toHaveCount(0);
  await shot(page, 'staff-clients');
});

test('a client is added with a vehicle, a user and its rules', async () => {
  await page.getByRole('button', { name: 'Add client' }).click();
  await page.getByRole('dialog').getByLabel('Client name').fill(clientName);
  await page.getByRole('dialog').getByRole('button', { name: 'Save' }).click();
  await expect(page).toHaveURL(/\/clients\/\d+$/);
  await expect(page.getByRole('table', { name: 'Clients' }).getByRole('row', { name: new RegExp(clientName) })).toHaveAttribute('aria-selected', 'true');
  await expect(page.getByRole('heading', { name: 'No vehicles yet' })).toBeVisible();
  await expect(page.getByRole('heading', { name: 'No users yet' })).toBeVisible();

  await page.getByRole('button', { name: 'Add vehicle' }).click();
  let dialog = page.getByRole('dialog');
  await dialog.getByLabel('Registration number').fill(regNo.toLowerCase());
  await dialog.getByLabel('Make').fill('Scania');
  await dialog.getByLabel('Model').fill('R500');
  await dialog.getByLabel('Speed limit (km/h)').fill('80');
  await dialog.getByRole('button', { name: 'Save' }).click();
  // Stored in capitals, whatever was typed.
  await expect(page.getByRole('table', { name: `Vehicles of ${clientName}` }).getByRole('row', { name: new RegExp(`${regNo}.*Scania.*80 km/h.*No tracker`) })).toBeVisible();

  await page.getByRole('button', { name: 'Add user' }).click();
  dialog = page.getByRole('dialog');
  await dialog.getByLabel('E-mail address').fill(clientAdmin.email);
  await dialog.getByLabel('Name').fill('Edith Example');
  await dialog.getByLabel('Role').selectOption('TENANT_ADMIN');
  await dialog.getByLabel('Password').fill(clientAdmin.password);
  await dialog.getByRole('button', { name: 'Save' }).click();
  await expect(panel(page, 'Users').getByText(`${clientAdmin.email} · Administrator`)).toBeVisible();

  const rules = panel(page, 'Trip rules and speed limit');
  await rules.getByLabel('Default speed limit (km/h)').fill('90');
  await rules.getByRole('button', { name: 'Save rules' }).click();
  await expect(rules.getByRole('status')).toHaveText('Saved.');
  // Outside the allowed range the server refuses and says why.
  await rules.getByLabel('Default speed limit (km/h)').fill('5');
  await rules.getByRole('button', { name: 'Save rules' }).click();
  await expect(rules.getByRole('alert')).toHaveText(/defaultSpeedLimitKmh must be greater than or equal to 10/);
  await rules.getByLabel('Default speed limit (km/h)').fill('90');

  const reporting = panel(page, 'Report days and AI summaries');
  await expect(reporting.getByLabel('Time zone')).toHaveValue('Africa/Harare');
  await reporting.getByLabel('Time zone').fill('Africa/Johannesburg');
  await reporting.getByRole('button', { name: 'Save' }).click();
  await expect(reporting.getByRole('status')).toHaveText('Saved.');
  await reporting.getByLabel('Time zone').fill('Mars/Olympus');
  await reporting.getByRole('button', { name: 'Save' }).click();
  await expect(reporting.getByRole('alert')).toBeVisible();
  await shot(page, 'staff-client-detail');

  // What was saved is what a reload shows.
  await page.reload();
  await expect(panel(page, 'Trip rules and speed limit').getByLabel('Default speed limit (km/h)')).toHaveValue('90');
  await expect(panel(page, 'Report days and AI summaries').getByLabel('Time zone')).toHaveValue('Africa/Johannesburg');
});

test('a tracker is added, activated and assigned to the vehicle', async () => {
  await page.getByRole('button', { name: 'Trackers' }).click();
  await expect(page.getByRole('heading', { level: 1, name: 'Trackers' })).toBeVisible();
  await expect(page.getByRole('table', { name: 'Trackers' }).getByRole('row', { name: /356307040000019.*FMC150.*Active.*Zambezi Haulage/ })).toBeVisible();

  await page.getByRole('button', { name: 'Add tracker' }).click();
  const dialog = page.getByRole('dialog');
  // A mistyped IMEI (wrong check digit) is refused by the server with a reason.
  await dialog.getByLabel('IMEI').fill(imei.slice(0, 14) + String((Number(imei[14]) + 1) % 10));
  await dialog.getByLabel('Model').selectOption('FMC920');
  await dialog.getByLabel('SIM phone number').fill('+263770000001');
  await dialog.getByRole('button', { name: 'Save' }).click();
  await expect(dialog.getByRole('alert')).toHaveText(/check digit/);
  await dialog.getByLabel('IMEI').fill(imei);
  await dialog.getByRole('button', { name: 'Save' }).click();
  await expect(page).toHaveURL(/\/devices\/\d+$/);

  const lifeCycle = page.locator('article.panel', { hasText: 'LIFE CYCLE' });
  await expect(lifeCycle.getByRole('heading', { level: 2 })).toHaveText('In stock');
  const history = page.getByRole('table', { name: 'Assignment history of this tracker' });
  await expect(history.getByRole('row')).toHaveCount(2);
  await expect(history.getByRole('row').nth(1)).toHaveText(/When it was added.*Now.*In stock.*Not on a vehicle/);
  await expect(page.getByRole('heading', { name: 'Only an active tracker takes commands' })).toBeVisible();
  await expect(panel(page, 'What it has been sending').getByText('Nothing received yet')).toBeVisible();

  await lifeCycle.getByRole('button', { name: /^Activate/ }).click();
  await expect(lifeCycle.getByRole('heading', { level: 2 })).toHaveText('Active');

  await lifeCycle.getByRole('button', { name: 'Assign to a client and vehicle' }).click();
  await page.getByRole('dialog').getByLabel('Client').selectOption({ label: clientName });
  await page.getByRole('dialog').getByLabel('Vehicle').selectOption({ label: regNo });
  await page.getByRole('dialog').getByRole('button', { name: 'Assign from now' }).click();
  await expect(history.getByRole('row')).toHaveCount(3);
  await expect(history.getByRole('row').nth(1)).toHaveText(new RegExp(`Now.*${clientName}.*${regNo}`));
  await expect(history.getByRole('row').nth(2)).toHaveText(/When it was added.*In stock/);
  await expect(history.getByRole('row').nth(2)).not.toHaveText(/Now/);
  const sending = panel(page, 'What it has been sending');
  await expect(sending.getByText(clientName)).toBeVisible();
  await expect(sending.getByText(regNo)).toBeVisible();
  await expect(page.getByRole('table', { name: 'Trackers' }).getByRole('row', { name: new RegExp(`${imei}.*Active.*${clientName}.*Fitted to a vehicle`) })).toBeVisible();
  await shot(page, 'staff-tracker-detail');
});

test('a command waits for the tracker, can be cancelled, and a forbidden one is refused', async () => {
  const commands = panel(page, 'Commands to the tracker');
  await commands.getByRole('button', { name: 'getinfo' }).click();
  const sent = commands.getByRole('table', { name: 'Commands sent to this tracker' }).getByRole('row', { name: /getinfo/ });
  // The tracker has never connected, so the command waits.
  await expect(sent).toHaveText(/Waiting/);
  await sent.getByRole('button', { name: 'Cancel' }).click();
  await expect(sent).toHaveText(/Cancelled/);

  await commands.getByRole('textbox', { name: 'Command' }).fill('setdigout 1');
  await commands.getByRole('button', { name: 'Send' }).click();
  await expect(commands.getByRole('alert')).toHaveText(/not a command that may be sent/);

  const report = panel(page, 'What it sent, counted');
  await report.getByRole('button', { name: 'Show' }).click();
  await expect(report.getByRole('heading', { name: 'No records in this period' })).toBeVisible();

  const settings = panel(page, 'How its records are read');
  await settings.getByLabel('Ignition comes from').selectOption('MOVEMENT');
  await settings.getByLabel('Offline after silence of (s)').fill('900');
  await settings.getByRole('button', { name: 'Save settings' }).click();
  await expect(settings.getByRole('status')).toHaveText('Saved.');
  await page.reload();
  await expect(panel(page, 'How its records are read').getByLabel('Ignition comes from')).toHaveValue('MOVEMENT');
  await expect(panel(page, 'How its records are read').getByLabel('Offline after silence of (s)')).toHaveValue('900');
  await shot(page, 'staff-tracker-commands');
});

test("the client's vehicle shows the tracker; retiring takes it off again", async () => {
  await page.getByRole('button', { name: 'Clients' }).click();
  await page.getByRole('table', { name: 'Clients' }).getByRole('row', { name: new RegExp(clientName) }).click();
  await expect(page.getByRole('table', { name: `Vehicles of ${clientName}` }).getByRole('row', { name: new RegExp(regNo) })).toHaveText(/Tracker fitted/);

  await page.getByRole('button', { name: 'Trackers' }).click();
  await page.getByLabel('Search trackers').fill(imei);
  const trackers = page.getByRole('table', { name: 'Trackers' });
  await expect(trackers.getByRole('row')).toHaveCount(2);
  await trackers.getByRole('row', { name: new RegExp(imei) }).click();

  const lifeCycle = page.locator('article.panel', { hasText: 'LIFE CYCLE' });
  page.once('dialog', dialog => void dialog.accept());
  await lifeCycle.getByRole('button', { name: 'Retire' }).click();
  await expect(lifeCycle.getByRole('heading', { level: 2 })).toHaveText('Retired');
  const history = page.getByRole('table', { name: 'Assignment history of this tracker' });
  await expect(history.getByRole('row')).toHaveCount(3);
  await expect(history.getByText('Now', { exact: true })).toHaveCount(0);
  await expect(page.getByRole('heading', { name: 'Only an active tracker takes commands' })).toBeVisible();
  // The cancelled command stays on record.
  await expect(panel(page, 'Commands to the tracker').getByRole('row', { name: /getinfo.*Cancelled/ })).toBeVisible();

  await lifeCycle.getByRole('button', { name: 'Reinstate' }).click();
  await expect(lifeCycle.getByRole('heading', { level: 2 })).toHaveText('In stock');
  await expect(history.getByRole('row')).toHaveCount(4);
  await expect(history.getByRole('row').nth(1)).toHaveText(/Now.*In stock.*Not on a vehicle/);
  await shot(page, 'staff-tracker-reinstated');
});

test('the new administrator signs in, archives the vehicle and changes their password', async ({ browser }, testInfo) => {
  const own = await openPage(browser, testInfo);
  try {
    await signIn(own, clientAdmin);
    await expect(own.getByRole('heading', { level: 1, name: clientName })).toBeVisible();
    await own.getByRole('button', { name: 'Live fleet' }).click();
    const vehicles = own.getByRole('table', { name: 'Vehicles' });
    await expect(vehicles.getByRole('row')).toHaveCount(2);
    await vehicles.getByRole('row', { name: new RegExp(`${regNo}.*No tracker`) }).click();

    await own.getByRole('button', { name: 'Edit' }).click();
    own.once('dialog', dialog => void dialog.accept());
    await own.getByRole('dialog').getByRole('button', { name: 'Archive vehicle' }).click();
    await expect(own).toHaveURL(/\/vehicles$/);
    // The live stream takes the vehicle off the list.
    await expect(own.getByText(regNo)).toHaveCount(0);
    await shot(own, 'client-after-archive');

    await own.getByRole('button', { name: 'Change your password' }).click();
    const dialog = own.getByRole('dialog');
    await dialog.getByLabel('Current password').fill('not-the-current-one');
    await dialog.getByLabel('New password', { exact: false }).first().fill(newPassword);
    await dialog.getByLabel('New password again').fill(newPassword);
    await dialog.getByRole('button', { name: 'Change password' }).click();
    await expect(dialog.getByRole('alert')).toHaveText(/current password is wrong/);
    await shot(own, 'client-password-dialog');
    await dialog.getByLabel('Current password').fill(clientAdmin.password);
    await dialog.getByRole('button', { name: 'Change password' }).click();

    await expect(own.getByRole('heading', { name: 'Sign in' })).toBeVisible();
    await expect(own.getByRole('status')).toHaveText('Password changed. Sign in with the new password.');
    await signIn(own, { email: clientAdmin.email, password: newPassword });
    await expect(own.getByRole('heading', { level: 1, name: clientName })).toBeVisible();
  } finally {
    await own.context().close();
  }
});

test('the archived vehicle is marked for staff; the client is suspended and reactivated', async () => {
  await page.getByRole('button', { name: 'Clients' }).click();
  await page.getByRole('table', { name: 'Clients' }).getByRole('row', { name: new RegExp(clientName) }).click();
  await expect(page.getByRole('table', { name: `Vehicles of ${clientName}` }).getByRole('row', { name: new RegExp(regNo) })).toHaveText(/\(archived\)/);

  const status = page.locator('article.panel', { hasText: 'STATUS' }).last();
  page.once('dialog', dialog => void dialog.accept());
  await status.getByRole('button', { name: 'Suspend client' }).click();
  await expect(status.getByRole('heading', { level: 2 })).toHaveText('Suspended');
  await expect(page.getByRole('table', { name: 'Clients' }).getByRole('row', { name: new RegExp(clientName) })).toHaveText(/Suspended/);
  await status.getByRole('button', { name: 'Reactivate client' }).click();
  await expect(status.getByRole('heading', { level: 2 })).toHaveText('Active');
  await shot(page, 'staff-client-final');
});
