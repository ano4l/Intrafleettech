#!/usr/bin/env node
// The throwaway stack the browser tests run against: its own database, Traccar and application, in containers, under
// its own project name and host ports, so it never touches the development stack or its data.
//
//   node e2e/stack.mjs up      create secrets (deploy/.env.e2e), build and start the stack, add the two
//                              demonstration clients (sign-ins in deploy/.env.e2e.demo)
//   node e2e/stack.mjs down    stop it and delete its volumes and both files
//
// Both files are ignored by git and hold only values made here for this stack. Host ports can be moved with
// IFT_E2E_APP_PORT, IFT_E2E_PG_PORT, IFT_E2E_TRACKER_PORT, IFT_E2E_TRACCAR_PORT and IFT_E2E_WEB_PORT (where the tests
// serve the frontend) when `up` first runs.
import { spawnSync } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { existsSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..', '..');
const deploy = join(root, 'deploy');
const envFile = join(deploy, '.env.e2e');
const demoFile = join(deploy, '.env.e2e.demo');
const compose = ['compose', '-p', 'intrafleettech-e2e', '-f', join(deploy, 'docker-compose.dev.yml'), '--env-file', envFile, '--profile', 'app'];

function run(command, args, { allowFailure = false } = {}) {
  const result = spawnSync(command, args, { stdio: 'inherit', cwd: root });
  if (result.error) throw new Error(`${command} could not be started: ${result.error.message}`);
  if (result.status !== 0 && !allowFailure) throw new Error(`${command} ${args.slice(0, 4).join(' ')} … ended with ${result.status}`);
  return result.status === 0;
}

function readEnv(file) {
  return Object.fromEntries(readFileSync(file, 'utf8').split(/\r?\n/)
    .filter(line => line.includes('=') && !line.trimStart().startsWith('#'))
    .map(line => [line.slice(0, line.indexOf('=')).trim(), line.slice(line.indexOf('=') + 1).trim()]));
}

function writeEnv() {
  const secret = bytes => randomBytes(bytes).toString('hex');
  const port = (name, fallback) => process.env[name] ?? String(fallback);
  const webPort = port('IFT_E2E_WEB_PORT', 4174);
  writeFileSync(envFile, [
    '# Written by frontend/e2e/stack.mjs for the throwaway browser-test stack. Not the development stack.',
    `POSTGRES_PASSWORD=${secret(24)}`,
    `IFT_OWNER_PASSWORD=${secret(24)}`,
    `IFT_APP_PASSWORD=${secret(24)}`,
    `IFT_SYSTEM_PASSWORD=${secret(24)}`,
    `TRACCAR_DB_PASSWORD=${secret(24)}`,
    `IFT_TRACCAR_READER_PASSWORD=${secret(24)}`,
    `IFT_INGEST_SECRET=${secret(32)}`,
    `IFT_JWT_SECRET=${secret(48)}`,
    'IFT_ADMIN_EMAIL=staff@e2e.test',
    `IFT_ADMIN_PASSWORD=${secret(12)}`,
    'TRACCAR_ADMIN_EMAIL=gateway@e2e.test',
    `TRACCAR_ADMIN_PASSWORD=${secret(24)}`,
    'TRACCAR_FORWARD_URL=http://app:8080/internal/ingest/traccar/positions',
    `IFT_APP_PORT=${port('IFT_E2E_APP_PORT', 8091)}`,
    `IFT_PG_PORT=${port('IFT_E2E_PG_PORT', 5439)}`,
    `IFT_TRACKER_PORT=${port('IFT_E2E_TRACKER_PORT', 5037)}`,
    `IFT_TRACCAR_WEB_PORT=${port('IFT_E2E_TRACCAR_PORT', 8092)}`,
    // Where the tests serve the frontend; the application refuses a browser's requests from any other origin.
    `IFT_E2E_WEB_PORT=${webPort}`,
    `FRONTEND_ORIGIN=http://localhost:${webPort}`,
    '',
  ].join('\n'), { mode: 0o600 });
}

async function waitFor(what, url, ready, minutes) {
  const until = Date.now() + minutes * 60_000;
  process.stdout.write(`Waiting for ${what} `);
  // A request to a port that accepts but does not answer yet holds nothing that keeps Node running (the timer of
  // AbortSignal.timeout does not either), and Node would end the script in the middle of the wait.
  const keepRunning = setInterval(() => undefined, 1_000);
  try {
    for (;;) {
      const abort = new AbortController();
      const limit = setTimeout(() => abort.abort(), 5_000);
      try {
        const response = await fetch(url, { signal: abort.signal });
        if (await ready(response)) break;
      } catch {
        // not listening yet
      } finally {
        clearTimeout(limit);
      }
      if (Date.now() > until) throw new Error(`${what} did not come up within ${minutes} minutes (${url})`);
      process.stdout.write('.');
      await new Promise(done => setTimeout(done, 3_000));
    }
  } finally {
    clearInterval(keepRunning);
  }
  process.stdout.write(' ready\n');
}

function python() {
  for (const name of process.platform === 'win32' ? ['python', 'py', 'python3'] : ['python3', 'python']) {
    const probe = spawnSync(name, ['--version'], { stdio: 'ignore' });
    if (!probe.error && probe.status === 0) return name;
  }
  throw new Error('Python 3 is needed to add the demonstration clients (deploy/seed-demo.py)');
}

async function up() {
  if (!existsSync(envFile)) {
    // Volumes left by an earlier run hold other passwords than the ones about to be made.
    writeEnv();
    run('docker', [...compose, 'down', '-v', '--remove-orphans'], { allowFailure: true });
    rmSync(demoFile, { force: true });
  }
  const env = readEnv(envFile);
  run('docker', [...compose, 'up', '-d', '--build']);
  const api = `http://127.0.0.1:${env.IFT_APP_PORT}`;
  await waitFor('the application', `${api}/actuator/health`, response => response.ok, 6);
  await waitFor('Traccar', `http://127.0.0.1:${env.IFT_TRACCAR_WEB_PORT}/api/server`, response => response.ok, 4);
  if (!existsSync(demoFile)) {
    run(python(), [join(deploy, 'seed-demo.py'), '--api', api, '--env-file', envFile, '--out', demoFile]);
  }
  console.log(`The browser-test stack is up: API on ${api}. Run the tests with "npm run e2e"; remove it with "npm run e2e:down".`);
}

function down() {
  if (existsSync(envFile)) run('docker', [...compose, 'down', '-v', '--remove-orphans'], { allowFailure: true });
  rmSync(envFile, { force: true });
  rmSync(demoFile, { force: true });
}

const action = process.argv[2];
try {
  if (action === 'up') await up();
  else if (action === 'down') down();
  else {
    console.error('usage: node e2e/stack.mjs up|down');
    process.exit(2);
  }
} catch (failure) {
  console.error(`\n${failure.message}`);
  if (action === 'up') {
    console.error('Application log (last lines):');
    run('docker', [...compose, 'logs', '--tail', '60', 'app'], { allowFailure: true });
  }
  process.exit(1);
}
