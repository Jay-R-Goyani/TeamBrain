import { useState } from "react";
import { useMe } from "@/api/hooks";
import { useGroups, useSetUserStatus, useUsers, type WorkspaceUser } from "@/api/workspace";
import { useAuth } from "@/auth/context";
import { ErrorState } from "@/components/States";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Confirm } from "@/components/ui/confirm";
import { Skeleton } from "@/components/ui/skeleton";
import { PageTitle } from "./AdminLayout";

export function UsersPage() {
  const [q, setQ] = useState("");
  const [query, setQuery] = useState("");
  const users = useUsers(query);
  const groups = useGroups();

  return (
    <>
      <PageTitle
        title="Users & groups"
        description="People come from your identity provider; their groups decide what they can see in TeamBrain."
      />

      <form
        onSubmit={(e) => {
          e.preventDefault();
          setQuery(q.trim());
        }}
        className="mb-4 flex gap-2"
        role="search"
      >
        <label htmlFor="user-search" className="sr-only">
          Find people
        </label>
        <input
          id="user-search"
          value={q}
          onChange={(e) => setQ(e.target.value)}
          placeholder="Find by name or email"
          className="h-10 w-full max-w-sm rounded-xl border border-border bg-surface px-3 text-sm placeholder:text-muted focus:border-ink focus:outline-none"
        />
        <Button type="submit">Search</Button>
      </form>

      {users.error && <ErrorState error={users.error} onRetry={() => users.refetch()} />}
      {users.isPending && <Skeleton className="h-64 rounded-2xl" />}
      {users.data && (
        <div className="overflow-x-auto rounded-2xl border border-border">
          <table className="w-full text-sm">
            <caption className="sr-only">People in this workspace</caption>
            <thead className="bg-surface-2 text-left text-muted">
              <tr>
                <th className="px-4 py-2.5 font-medium">Name</th>
                <th className="px-4 py-2.5 font-medium">Groups</th>
                <th className="px-4 py-2.5 font-medium">Access</th>
                <th className="px-4 py-2.5" />
              </tr>
            </thead>
            <tbody className="divide-y divide-border">
              {users.data.map((u) => (
                <UserRow key={u.id} user={u} />
              ))}
            </tbody>
          </table>
          {users.data.length === 0 && <p className="px-4 py-8 text-center text-muted">No one matches “{query}”.</p>}
        </div>
      )}

      <section className="mt-12">
        <h2 className="mb-3 text-lg font-semibold">Groups</h2>
        {groups.isPending && <Skeleton className="h-24 rounded-2xl" />}
        {groups.error && <ErrorState error={groups.error} onRetry={() => groups.refetch()} />}
        {groups.data?.length === 0 && <p className="text-sm text-muted">No groups yet.</p>}
        {groups.data && (
          <ul className="grid gap-2 sm:grid-cols-2 lg:grid-cols-3">
            {groups.data.map((g) => (
              <li key={g.key} className="flex items-center justify-between rounded-xl border border-border px-4 py-3 text-sm">
                <span className="font-medium">{g.name}</span>
                <span className="text-muted">{g.memberCount} people</span>
              </li>
            ))}
          </ul>
        )}
      </section>
    </>
  );
}

function UserRow({ user: u }: { user: WorkspaceUser }) {
  const { user } = useAuth();
  const me = useMe(!!user);
  const setStatus = useSetUserStatus();
  const [confirming, setConfirming] = useState(false);
  const active = u.status === "active";
  const self = me.data?.email === u.email;

  return (
    <tr>
      <td className="px-4 py-3">
        <p className="font-medium">{u.displayName}</p>
        <p className="text-muted">{u.email}</p>
      </td>
      <td className="px-4 py-3">
        <div className="flex max-w-md flex-wrap gap-1">
          {u.groups.map((g) => (
            <Badge key={g}>{g}</Badge>
          ))}
        </div>
      </td>
      <td className="px-4 py-3">
        <span className={active ? "text-ok" : "text-muted"}>{active ? "Active" : "Disabled"}</span>
        {setStatus.error && (
          <p role="alert" className="text-xs text-danger">
            {setStatus.error.message}
          </p>
        )}
      </td>
      <td className="px-4 py-3 text-right">
        {!self && (
          <Button size="sm" variant="ghost" onClick={() => (active ? setConfirming(true) : setStatus.mutate({ id: u.id, status: "active" }))}>
            {active ? "Disable" : "Enable"}
          </Button>
        )}
        <Confirm
          open={confirming}
          onOpenChange={setConfirming}
          title={`Disable ${u.displayName}?`}
          action="Disable"
          onConfirm={() => setStatus.mutate({ id: u.id, status: "disabled" })}
        >
          They lose access to TeamBrain right away, including answers and searches they've already run.
        </Confirm>
      </td>
    </tr>
  );
}
