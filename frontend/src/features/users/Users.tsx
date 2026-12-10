import { useState } from 'react';
import { Plus } from 'lucide-react';
import { api } from '../../api/client';
import type { ClientUser } from '../../api/types';
import { useAction, useLoad, useSession } from '../../app/state';
import { DataTable, Dialog, ErrorLine, Field, Loaded, Notice, PageHeader, StatusPill, WorkspacePanel } from '../../components/ModulePrimitives';
import { count, formatDateTime } from '../../lib/format';

export const ROLE_OPTIONS = [
  { value: 'TENANT_ADMIN', label: 'Administrator: manages users, vehicles, drivers and tags' },
  { value: 'DISPATCHER', label: 'Dispatcher: manages vehicles, drivers and tags; acknowledges events' },
  { value: 'VIEWER', label: 'Viewer: read only' },
] as const;
export const ROLE_SHORT = { TENANT_ADMIN: 'Administrator', DISPATCHER: 'Dispatcher', VIEWER: 'Viewer' } as const;

/** The organisation's own users. Administrators only. */
export function Users() {
  const me = useSession().user!;
  const users = useLoad(() => api.get<ClientUser[]>('/users'), []);
  const [form, setForm] = useState<ClientUser | 'new' | null>(null);
  return <div className="content reveal module-page">
    <PageHeader eyebrow="ADMINISTRATION" title="Users" summary={users.data ? <><b>{count(users.data.length, 'user')}</b> in {me.tenantName}</> : 'Loading…'}
      actions={<button className="primary secondary-button" onClick={() => setForm('new')}><Plus/> Add user</button>}/>
    <WorkspacePanel eyebrow="ACCOUNTS" title="People who can sign in" meta="Changing a role, a password or the status ends that user's sessions">
      <Loaded state={users}>{list => <DataTable label="Users" headers={['Name', 'E-mail', 'Role', 'Status', 'Last sign-in']} onSelect={id => setForm(list.find(user => user.id === id) ?? null)}
        empty={<Notice kind="empty" title="No users"/>}
        rows={list.map(user => ({
          id: user.id,
          cells: [<b>{user.displayName}{user.id === me.id ? ' (you)' : ''}</b>, user.email, ROLE_SHORT[user.role],
            <StatusPill tone={user.status === 'ACTIVE' ? 'healthy' : 'neutral'}>{user.status === 'ACTIVE' ? 'Active' : 'Disabled'}</StatusPill>,
            formatDateTime(user.lastLoginAt)],
        }))}/>}</Loaded>
    </WorkspacePanel>
    {form && <UserForm user={form === 'new' ? undefined : form} path="/users" onClose={() => setForm(null)} onSaved={() => { setForm(null); users.reload(); }}/>}
  </div>;
}

/** Create a user, or change one. `path` is the collection to post to; editing is offered only where the API has it. */
export function UserForm({ user, path, onClose, onSaved }: { user?: ClientUser; path: string; onClose: () => void; onSaved: () => void }) {
  const [email, setEmail] = useState(user?.email ?? '');
  const [displayName, setDisplayName] = useState(user?.displayName ?? '');
  const [role, setRole] = useState<string>(user?.role ?? 'VIEWER');
  const [status, setStatus] = useState<string>(user?.status ?? 'ACTIVE');
  const [password, setPassword] = useState('');
  const action = useAction();
  const passwordOk = user ? password === '' || password.length >= 12 : password.length >= 12;
  const save = () => action.run(() => user
    ? api.put(`${path}/${user.id}`, { displayName, role, status, password: password || null })
    : api.post(path, { email, displayName, role, password })).then(ok => { if (ok) onSaved(); });
  return <Dialog title={user ? `Edit ${user.displayName}` : 'Add user'} onClose={onClose}
    footer={<><button className="secondary-button" onClick={onClose}>Cancel</button>
      <button className="primary secondary-button" disabled={action.busy || !displayName.trim() || !email.trim() || !passwordOk} onClick={() => void save()}>{action.busy ? 'Saving…' : 'Save'}</button></>}>
    <div className="form-grid">
      <Field label="E-mail address"><input type="email" value={email} maxLength={200} disabled={!!user} onChange={event => setEmail(event.target.value)} autoFocus={!user}/></Field>
      <Field label="Name"><input value={displayName} maxLength={100} onChange={event => setDisplayName(event.target.value)}/></Field>
      <Field label="Role"><select value={role} onChange={event => setRole(event.target.value)}>
        {ROLE_OPTIONS.map(option => <option key={option.value} value={option.value}>{option.label}</option>)}
      </select></Field>
      {user && <Field label="Status"><select value={status} onChange={event => setStatus(event.target.value)}>
        <option value="ACTIVE">Active</option><option value="DISABLED">Disabled: cannot sign in</option>
      </select></Field>}
      <Field label={user ? 'New password' : 'Password'} hint={user ? 'Leave empty to keep the current one. At least 12 characters.' : 'At least 12 characters. Give it to the user in person.'}>
        <input type="password" autoComplete="new-password" value={password} maxLength={200} onChange={event => setPassword(event.target.value)}/>
      </Field>
    </div>
    <ErrorLine message={action.error}/>
  </Dialog>;
}
