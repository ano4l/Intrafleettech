import { useEffect, useState } from 'react';
import { api, query } from '../../api/client';
import type { BenchReport, CommandList, Device, TrackerCommand } from '../../api/types';
import { useAction, useLoad } from '../../app/state';
import { DataTable, ErrorLine, Field, KeyValues, Loaded, Notice, StatusPill, WorkspacePanel, type Tone } from '../../components/ModulePrimitives';
import { formatDateTime, formatDuration } from '../../lib/format';

const COMMAND_TONE: Record<TrackerCommand['status'], Tone> = {
  QUEUED: 'blue', SENT: 'warning', ANSWERED: 'healthy', NO_REPLY: 'critical', EXPIRED: 'neutral', CANCELLED: 'neutral',
};
const COMMAND_TEXT: Record<TrackerCommand['status'], string> = {
  QUEUED: 'Waiting', SENT: 'Sent', ANSWERED: 'Answered', NO_REPLY: 'No reply', EXPIRED: 'Expired', CANCELLED: 'Cancelled',
};
const CONNECTION_TEXT: Record<string, string> = {
  online: 'Connected now',
  offline: 'Not connected; a command waits until it connects',
  unknown: 'No data for a while; the connection may still be open',
  unavailable: 'Connection state not available',
};
const SHORTCUTS = ['getinfo', 'getver', 'getgps', 'getimeiccid'];

/** Parameters 2000 to 2099 are the tracker's network and server settings; the server asks for a confirmation. */
const changesConnection = (command: string) => /^\s*setparam\s/i.test(command) && /(^|[\s;])\s*20\d\d\s*:/.test(command.replace(/^\s*setparam/i, ''));

/**
 * Text commands to one tracker and what it answered. A command goes out only while the tracker is connected; until
 * then it waits, and it is dropped at its expiry time.
 */
export function TrackerCommands({ device }: { device: Device }) {
  const path = `/platform/devices/${device.id}/commands`;
  const list = useLoad(() => api.get<CommandList>(path), [device.id, device.status]);
  const [command, setCommand] = useState('');
  const [expires, setExpires] = useState('60');
  const action = useAction();
  const pending = list.data?.commands.some(item => item.status === 'QUEUED' || item.status === 'SENT') ?? false;
  const reload = list.reload;
  useEffect(() => {
    if (!pending) return;
    const timer = setInterval(reload, 3000);
    return () => clearInterval(timer);
  }, [pending, reload]);

  const send = async (text: string) => {
    const risky = changesConnection(text);
    if (risky && !confirm('This changes the tracker\'s network or server settings. A wrong value cuts the tracker off until someone visits the vehicle. Send it?')) return;
    if (await action.run(() => api.post(path, { command: text, expiresInMinutes: Number(expires), confirmConnectionChange: risky }))) {
      setCommand('');
      reload();
    }
  };
  const cancel = async (id: number) => {
    if (await action.run(() => api.del(`${path}/${id}`))) reload();
  };

  if (device.status !== 'ACTIVE') {
    return <WorkspacePanel eyebrow="COMMANDS" title="Commands to the tracker">
      <Notice kind="empty" title="Only an active tracker takes commands">Activate the tracker first; the earlier commands stay on record.</Notice>
      <Loaded state={list}>{data => data.commands.length ? <CommandTable commands={data.commands} onCancel={cancel} busy={action.busy}/> : null}</Loaded>
    </WorkspacePanel>;
  }
  return <WorkspacePanel eyebrow="COMMANDS" title="Commands to the tracker"
    meta={list.data ? CONNECTION_TEXT[list.data.connection] ?? list.data.connection : 'Loading…'}
    action={<button className="text-button" onClick={reload}>Refresh</button>}>
    <form className="module-toolbar filter-bar" onSubmit={event => { event.preventDefault(); if (command.trim()) void send(command); }}>
      <Field label="Command" hint={list.data ? `Allowed: ${list.data.allowed.join(', ')}` : undefined}>
        <input className="command-input" value={command} maxLength={500} spellCheck={false} autoComplete="off"
          placeholder="getparam 2004" onChange={event => setCommand(event.target.value)}/>
      </Field>
      <Field label="Wait for the tracker up to">
        <select value={expires} onChange={event => setExpires(event.target.value)}>
          <option value="5">5 minutes</option><option value="60">1 hour</option><option value="360">6 hours</option><option value="1440">24 hours</option>
        </select>
      </Field>
      <button className="primary secondary-button" disabled={action.busy || !command.trim()}>Send</button>
      <div className="shortcut-row">{SHORTCUTS.filter(word => list.data?.allowed.includes(word) ?? true).map(word =>
        <button key={word} type="button" className="secondary-button" disabled={action.busy} onClick={() => void send(word)}>{word}</button>)}</div>
    </form>
    <div className="panel-body tight"><ErrorLine message={action.error}/></div>
    <Loaded state={list}>{data => <CommandTable commands={data.commands} onCancel={cancel} busy={action.busy}/>}</Loaded>
    <p className="footnote">Reading and configuration commands only. Nothing here can switch an output or control the vehicle.</p>
  </WorkspacePanel>;
}

function CommandTable({ commands, onCancel, busy }: { commands: TrackerCommand[]; onCancel: (id: number) => void; busy: boolean }) {
  return <DataTable label="Commands sent to this tracker" headers={['Queued', 'Command', 'State', 'Answer', '']}
    empty={<Notice kind="empty" title="No commands yet">Try getinfo: the tracker answers with its state in one line.</Notice>}
    rows={commands.map(item => ({
      id: item.id,
      risk: item.status === 'NO_REPLY',
      cells: [
        <span className="nowrap" title={item.sentBy ? `By ${item.sentBy}` : undefined}>{formatDateTime(item.createdAt)}</span>,
        <code className="command-text">{item.command}</code>,
        <StatusPill tone={COMMAND_TONE[item.status]}>{COMMAND_TEXT[item.status]}</StatusPill>,
        item.response != null
          ? <code className="command-text answer">{item.response}</code>
          : <span className="muted">{item.note ?? (item.status === 'SENT' ? 'Waiting for the answer…' : item.status === 'QUEUED' ? `Waits until ${formatDateTime(item.expiresAt)}` : '')}</span>,
        item.status === 'QUEUED' ? <button className="text-button" disabled={busy} onClick={() => onCancel(item.id)}>Cancel</button> : null,
      ],
    }))}/>;
}

const PERIODS: [string, string][] = [['1', 'Last hour'], ['24', 'Last 24 hours'], ['72', 'Last 72 hours'], ['168', 'Last 7 days']];
const number = (value: number | null | undefined, digits = 0) => (value == null ? 'n/a' : value.toLocaleString('en-GB', { maximumFractionDigits: digits }));

/**
 * What the tracker really sent in a period, counted from the stored records: the bench checks and the measurements
 * of the plan (which readings arrive and in what range, the tag, outages and backlogs, events, records per day).
 */
export function TrackerBenchReport({ device }: { device: Device }) {
  const [hours, setHours] = useState('24');
  const [open, setOpen] = useState(false);
  const report = useLoad(
    () => (open ? api.get<BenchReport>(`/platform/devices/${device.id}/bench-report${query({ from: new Date(Date.now() - Number(hours) * 3_600_000).toISOString() })}`) : Promise.resolve(undefined)),
    [device.id, hours, open]);

  return <WorkspacePanel eyebrow="BENCH REPORT" title="What it sent, counted" meta="For bench validation and the 72-hour measurement"
    action={open
      ? <span className="panel-actions"><select aria-label="Period" value={hours} onChange={event => setHours(event.target.value)}>
          {PERIODS.map(([value, label]) => <option key={value} value={value}>{label}</option>)}</select>
          <button className="text-button" onClick={report.reload}>Refresh</button></span>
      : <button className="text-button" onClick={() => setOpen(true)}>Show</button>}>
    {!open ? <p className="footnote">Counts every stored record of the period; open it when you need it.</p>
      : <Loaded state={report}>{data => !data ? null : data.totals.records === 0
        ? <Notice kind="empty" title="No records in this period"/>
        : <>
          <KeyValues items={[
            ['Records', `${number(data.totals.records)} (${number(data.totals.perDay, 1)} a day) · ${number(data.totals.withFix)} with a valid fix`],
            ['First and last', `${formatDateTime(data.totals.first)} to ${formatDateTime(data.totals.last)}`],
            ['Recovered by reconciliation', number(data.totals.reconciled)],
            ['Arrived late (after newer records)', number(data.totals.lateRecords)],
            ['Delay from record to arrival', `median ${formatDuration(data.totals.delayP50S ?? 0)} · 95% under ${formatDuration(data.totals.delayP95S ?? 0)} · longest ${formatDuration(data.totals.delayMaxS ?? 0)}`],
            ['Longest stretches without a record', data.gaps.length ? data.gaps.slice(0, 3).map(gap => `${formatDuration(gap.seconds)} from ${formatDateTime(gap.from)}`).join(' · ') : 'n/a'],
            ['Driver tags', data.tags.length ? data.tags.map(tag => `${tag.value} on ${number(tag.records)} records`).join(' · ') : 'None seen'],
            ['Event records', data.events.length ? data.events.map(event => `${event.key ?? `AVL ${event.eventIoId}`} × ${number(event.records)}${event.values.length ? ` (${event.values.join(', ')})` : ''}`).join(' · ') : 'None'],
            ['Refused records', data.quarantined.length ? data.quarantined.map(item => `${item.reason} × ${number(item.records)}`).join(' · ') : 'None'],
            ['Stored size', `${number(data.storage.avgRecordBytes)} bytes a record before compression${data.storage.tableBytesPerRecord != null ? ` · ${number(data.storage.tableBytesPerRecord)} bytes a record on disk across all trackers` : ''}`],
          ]}/>
          <DataTable label="Readings in the period" headers={['Reading', 'On records', 'Smallest', 'Largest', 'Different values', 'Newest value']}
            rows={data.readings.map(reading => ({
              id: reading.key,
              risk: !reading.known,
              cells: [
                <code className="command-text">{reading.key}</code>,
                `${number(reading.records)} (${Math.round(reading.share * 100)}%)`,
                number(reading.min, 2), number(reading.max, 2), number(reading.distinct),
                <code className="command-text answer">{reading.last}</code>,
              ],
            }))}/>
          <p className="footnote">A highlighted reading is one the dictionary has no name for yet; it is stored under its AVL number.</p>
        </>}</Loaded>}
  </WorkspacePanel>;
}
