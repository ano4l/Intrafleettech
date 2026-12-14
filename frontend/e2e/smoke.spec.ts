import { LIMPOPO_VEHICLES, ZAMBEZI_VEHICLES, accounts, apiSignIn, expect, signIn, test } from './support';

// The least the application must do for a client: sign in, show its own fleet, and refuse another client's vehicle.

test('a wrong sign-in is refused with a message', async ({ page }) => {
  await page.goto('/');
  await page.getByLabel('E-mail address').fill('nobody@e2e.test');
  await page.getByLabel('Password').fill('not-the-password');
  await page.getByRole('button', { name: 'Sign in' }).click();
  await expect(page.getByRole('alert')).toHaveText(/Wrong e-mail address or password/);
  await expect(page.getByRole('heading', { name: 'Sign in' })).toBeVisible();
});

test('a client signs in and its fleet loads', async ({ page }) => {
  await signIn(page, accounts().zambeziAdmin);
  await expect(page.getByRole('heading', { level: 1 })).toBeVisible();
  await expect(page.getByText('Live stream connected')).toBeVisible();

  await page.getByRole('button', { name: 'Live fleet' }).click();
  const vehicles = page.getByRole('table', { name: 'Vehicles' });
  for (const regNo of ZAMBEZI_VEHICLES) await expect(vehicles.getByRole('row', { name: new RegExp(regNo) })).toBeVisible();
  await expect(vehicles.getByRole('row')).toHaveCount(ZAMBEZI_VEHICLES.length + 1);
  for (const regNo of LIMPOPO_VEHICLES) await expect(page.getByText(regNo)).toHaveCount(0);

  // A vehicle opens, and a reload keeps the session and the page.
  await vehicles.getByRole('row', { name: /AFH 4821/ }).click();
  await expect(page).toHaveURL(/\/vehicles\/\d+$/);
  await expect(page.getByRole('heading', { level: 1 })).toContainText('AFH 4821');
  await page.reload();
  await expect(page.getByRole('heading', { level: 1 })).toContainText('AFH 4821');
});

test("one client cannot open another client's vehicle", async ({ page, request }) => {
  // The other client's vehicle ids, read with its own sign-in.
  const limpopo = await apiSignIn(page, accounts().limpopoAdmin);
  const theirs = await request.get('/api/v1/fleet/vehicles', { headers: { Authorization: `Bearer ${limpopo}` } });
  const target = ((await theirs.json()) as { id: number; regNo: string }[])[0];
  expect(LIMPOPO_VEHICLES).toContain(target.regNo);

  const token = await signIn(page, accounts().zambeziViewer);
  await page.goto(`/vehicles/${target.id}`);
  await expect(page.getByRole('heading', { name: 'Vehicle not found' })).toBeVisible();
  await expect(page.getByText(target.regNo)).toHaveCount(0);

  // The server itself answers "not found", whatever the page does.
  const headers = { Authorization: `Bearer ${token}` };
  for (const path of [`/vehicles/${target.id}`, `/fleet/vehicles/${target.id}`, `/vehicles/${target.id}/positions`, `/vehicles/${target.id}/trips`]) {
    expect((await request.get(`/api/v1${path}`, { headers })).status(), path).toBe(404);
  }
  expect(await (await request.get(`/api/v1/trips?vehicleId=${target.id}`, { headers })).json()).toEqual([]);
});
