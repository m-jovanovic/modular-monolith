import { useState } from 'react';
import { api, roleNames, type UserProfile } from './api';
import {
  ActionForm,
  Badge,
  date,
  field,
  Filter,
  Listing,
  matches,
  Modal,
  SearchBox,
  Title,
  words,
  type ScreenProps
} from './ui';
import { useSearch } from './scan';
import { latest, typingPause, useList } from './workspace';

const fullName = (user: UserProfile) => user.firstName + ' ' + user.lastName;
const statusOf = (user: UserProfile) => (user.isActive ? 'Active' : 'Deactivated');

export default function Users({ version, token, userId, done }: ScreenProps & { userId: string }) {
  const [active, setActive] = useState<UserProfile | null>(null);
  const [query, setQuery] = useState('');
  const [role, setRole] = useState('');
  const [status, setStatus] = useState('');
  const search = query.trim();
  const list = useList(
    'users',
    version,
    (page, signal) => api.getUsers(token, page, signal, search),
    { key: search, delay: search ? typingPause : 0 }
  );
  const users = useSearch(
    list,
    role || status ? role + '|' + status : '',
    (u) =>
      (!list.stale || matches(query, fullName(u), u.email)) &&
      (!role || u.roles.includes(role)) &&
      (!status || statusOf(u) === status)
  );
  const selected = active && latest(list, active);
  const finish = (message: string) => {
    setActive(null);
    done(message);
  };
  return (
    <>
      <Title title="Users" description="See who has access, change what they can do, or take it away." />
      <section className="panel">
        <div className="toolbar">
          <SearchBox value={query} change={setQuery} label="Search by name or email" />
          <Filter label="All roles" value={role} change={setRole} options={roleNames} />
          <Filter
            label="All statuses"
            value={status}
            change={setStatus}
            options={['Active', 'Deactivated']}
          />
        </div>
        <Listing list={list} search={users} empty="No users match this view.">
          <table>
            <thead>
              <tr>
                <th>Name / Email</th>
                <th>Status</th>
                <th>Role</th>
                <th>Joined</th>
              </tr>
            </thead>
            <tbody>
              {users.rows.map((u) => (
                <tr key={u.id}>
                  <td>
                    <button className="product-cell" onClick={() => setActive(u)}>
                      <span>
                        <strong>{fullName(u)}</strong>
                        <small>{u.email}</small>
                      </span>
                    </button>
                  </td>
                  <td>
                    <Badge status={statusOf(u)} />
                  </td>
                  <td>{words(u.roles.join(', '))}</td>
                  <td>{date(u.createdAtUtc)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </Listing>
      </section>
      {selected && (
        <Modal title={fullName(selected)} close={() => setActive(null)}>
          <div className="detail">
            <div className="record-id">
              {selected.email}
              <Badge status={statusOf(selected)} />
            </div>
            {selected.id === userId ? (
              <p>
                This is your own account, with the {words(selected.roles.join(', '))} role. Another
                administrator can change the role or deactivate the account.
              </p>
            ) : (
              <>
                <ActionForm
                  submit="Change role"
                  done={finish}
                  save={async (f) => {
                    const next = field(f, 'role');
                    await api.changeUserRole(selected.id, next, token);
                    return `${fullName(selected)} now has the ${words(next)} role.`;
                  }}
                >
                  <label>
                    Role
                    <select name="role" defaultValue={selected.roles[0]}>
                      {roleNames.map((name) => (
                        <option key={name} value={name}>
                          {words(name)}
                        </option>
                      ))}
                    </select>
                  </label>
                  <small>
                    This takes effect within a minute. They see the pages for the new role the next
                    time they sign in.
                  </small>
                </ActionForm>
                {selected.isActive ? (
                  <details>
                    <summary>Deactivate user</summary>
                    <ActionForm
                      danger
                      submit="Confirm deactivation"
                      done={finish}
                      save={async () => {
                        await api.setUserActive(selected.id, false, token);
                        return `${fullName(selected)} no longer has access.`;
                      }}
                    >
                      <p>
                        They lose access within a minute and can’t sign in again. Their orders stay,
                        and you can reactivate them later.
                      </p>
                    </ActionForm>
                  </details>
                ) : (
                  <ActionForm
                    submit="Reactivate user"
                    done={finish}
                    save={async () => {
                      await api.setUserActive(selected.id, true, token);
                      return `${fullName(selected)} has access again.`;
                    }}
                  />
                )}
              </>
            )}
          </div>
        </Modal>
      )}
    </>
  );
}
