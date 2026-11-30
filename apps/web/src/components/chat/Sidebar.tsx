import * as Dialog from "@radix-ui/react-dialog";
import { LogOut, MoreHorizontal, Network, PanelLeftClose, Pencil, PlugZap, Search, Settings2, SquarePen, Trash2, UserRoundSearch } from "lucide-react";
import { useState, type KeyboardEvent } from "react";
import { Link, NavLink, useNavigate, useParams } from "react-router";
import { useConversations, useDeleteConversation, useMe, useRenameConversation } from "@/api/hooks";
import type { ConversationSummary } from "@/api/schemas";
import { useAuth } from "@/auth/context";
import { DemoBadge } from "@/components/ui/badge";
import { Confirm } from "@/components/ui/confirm";
import { MenuContent, MenuItem, MenuRoot, MenuSeparator, MenuTrigger } from "@/components/ui/menu";
import { historyGroup } from "@/lib/dates";
import { cn, initials } from "@/lib/utils";
import { Logo } from "./Logo";

export function Sidebar({ onClose, onNavigate }: { onClose: () => void; onNavigate?: () => void }) {
  const { user } = useAuth();
  const sub = user?.profile.sub ?? "";
  const me = useMe(!!user);
  const conversations = useConversations(sub);
  const [filter, setFilter] = useState("");
  const [explaining, setExplaining] = useState(false);

  const visible = (conversations.data ?? []).filter((c) => c.title.toLowerCase().includes(filter.trim().toLowerCase()));
  const groups = new Map<string, ConversationSummary[]>();
  for (const c of visible) {
    const key = historyGroup(c.updatedAt);
    groups.set(key, [...(groups.get(key) ?? []), c]);
  }

  return (
    <div className="flex h-full w-[264px] flex-col bg-sidebar">
      <div className="flex h-14 items-center justify-between px-3">
        <Link to="/" onClick={onNavigate} className="flex items-center gap-2 rounded-lg px-2 py-1.5 font-semibold hover:bg-surface-3">
          <Logo className="size-6" /> TeamBrain
        </Link>
        <button onClick={onClose} className="rounded-lg p-2 text-muted hover:bg-surface-3" aria-label="Close sidebar">
          <PanelLeftClose className="size-5" />
        </button>
      </div>

      <div className="space-y-0.5 px-3">
        <NavLink to="/" end onClick={onNavigate} className={navItem}>
          <SquarePen className="size-4" /> New chat
        </NavLink>
        <NavLink to="/search" onClick={onNavigate} className={navItem}>
          <Search className="size-4" /> Search company knowledge
        </NavLink>
        <NavLink to="/people" onClick={onNavigate} className={navItem}>
          <UserRoundSearch className="size-4" /> Find people
        </NavLink>
        <NavLink to="/graph" onClick={onNavigate} className={navItem}>
          <Network className="size-4" /> Explore knowledge graph
        </NavLink>
        {me.data?.admin ? (
          <NavLink to="/admin/connections" onClick={onNavigate} className={navItem({ isActive: false })}>
            <PlugZap className="size-4" /> Connect company tools
          </NavLink>
        ) : (
          <button onClick={() => setExplaining(true)} className={cn(navItem({ isActive: false }), "w-full text-left")}>
            <PlugZap className="size-4" /> Connect company tools
          </button>
        )}
      </div>
      <Explain open={explaining} onOpenChange={setExplaining} workspace={me.data?.workspaceName || "your workspace"} />

      <div className="mt-4 px-3">
        <label htmlFor="history-filter" className="sr-only">
          Search your chats
        </label>
        <input
          id="history-filter"
          value={filter}
          onChange={(e) => setFilter(e.target.value)}
          placeholder="Search chats"
          className="h-9 w-full rounded-lg border border-border bg-surface px-3 text-sm placeholder:text-muted focus:outline-none focus-visible:ring-2 focus-visible:ring-accent"
        />
      </div>

      <div className="mt-2 flex-1 overflow-y-auto px-3 pb-3" aria-label="Your chats">
        {conversations.isPending && <p className="px-2 py-3 text-sm text-muted">Loading chats…</p>}
        {conversations.isError && <p className="px-2 py-3 text-sm text-danger">Your chats couldn't be loaded.</p>}
        {conversations.data?.length === 0 && (
          <p className="px-2 py-3 text-sm text-muted">Your chats will appear here.</p>
        )}
        {conversations.data && conversations.data.length > 0 && visible.length === 0 && (
          <p className="px-2 py-3 text-sm text-muted">No chats match “{filter}”.</p>
        )}
        {[...groups].map(([group, items]) => (
          <section key={group} className="mt-4">
            <h2 className="px-2 pb-1 text-xs font-medium text-muted">{group}</h2>
            <ul className="space-y-0.5">
              {items.map((c) => (
                <ConversationItem key={c.id} conversation={c} user={sub} onNavigate={onNavigate} />
              ))}
            </ul>
          </section>
        ))}
      </div>

      <UserMenu />
    </div>
  );
}

const navItem = ({ isActive }: { isActive: boolean }) =>
  cn("flex items-center gap-2.5 rounded-lg px-2 py-2 text-sm hover:bg-surface-3", isActive && "bg-surface-3 font-medium");

function ConversationItem({ conversation, user, onNavigate }: {
  conversation: ConversationSummary;
  user: string;
  onNavigate?: () => void;
}) {
  const { conversationId } = useParams();
  const navigate = useNavigate();
  const rename = useRenameConversation(user);
  const remove = useDeleteConversation(user);
  const [editing, setEditing] = useState(false);
  const [title, setTitle] = useState(conversation.title);
  const [confirming, setConfirming] = useState(false);
  const active = conversationId === conversation.id;

  const startEditing = () => {
    // start from the current name, not one typed (or renamed elsewhere) earlier
    setTitle(conversation.title);
    rename.reset();
    setEditing(true);
  };
  const save = () => {
    const next = title.trim();
    setEditing(false);
    if (next && next !== conversation.title) {
      rename.mutate({ id: conversation.id, title: next.slice(0, 120) }, { onError: () => setTitle(conversation.title) });
    } else setTitle(conversation.title);
  };
  const onKey = (e: KeyboardEvent<HTMLInputElement>) => {
    if (e.key === "Enter") save();
    if (e.key === "Escape") {
      setTitle(conversation.title);
      setEditing(false);
    }
  };

  if (editing) {
    return (
      <li>
        <input
          autoFocus
          aria-label="Chat name"
          value={title}
          maxLength={120}
          onChange={(e) => setTitle(e.target.value)}
          onBlur={save}
          onKeyDown={onKey}
          className="h-9 w-full rounded-lg border border-accent bg-surface px-2 text-sm focus:outline-none"
        />
      </li>
    );
  }
  return (
    <li>
    <div className={cn("group relative flex items-center rounded-lg hover:bg-surface-3", active && "bg-surface-3")}>
      <Link
        to={`/c/${conversation.id}`}
        onClick={onNavigate}
        aria-current={active ? "page" : undefined}
        className="min-w-0 flex-1 truncate px-2 py-2 text-sm"
        title={conversation.title}
      >
        {rename.isPending ? title : conversation.title}
      </Link>
      <MenuRoot>
        <MenuTrigger
          className="mr-1 rounded-md p-1 text-muted opacity-0 hover:text-content focus:opacity-100 group-hover:opacity-100 data-[state=open]:opacity-100 max-md:opacity-100 [@media(hover:none)]:opacity-100"
          aria-label={`Options for ${conversation.title}`}
        >
          <MoreHorizontal className="size-4" />
        </MenuTrigger>
        <MenuContent>
          <MenuItem onSelect={startEditing}>
            <Pencil /> Rename
          </MenuItem>
          <MenuItem danger onSelect={() => setConfirming(true)}>
            <Trash2 /> Delete
          </MenuItem>
        </MenuContent>
      </MenuRoot>
      <Confirm
        open={confirming}
        onOpenChange={setConfirming}
        title="Delete chat?"
        action="Delete"
        pendingLabel="Deleting…"
        onConfirm={() =>
          remove.mutateAsync(conversation.id).then(() => {
            if (active) navigate("/");
          })
        }
      >
        This deletes <strong className="text-content">{conversation.title}</strong> and its answers. It can't be undone.
      </Confirm>
    </div>
      {rename.isError && (
        <p role="alert" className="px-2 pb-1 text-xs text-danger">
          Couldn't rename this chat. Try again.
        </p>
      )}
    </li>
  );
}

function UserMenu() {
  const { user, signOut } = useAuth();
  const me = useMe(!!user);
  const navigate = useNavigate();
  const name = me.data?.displayName ?? user?.profile.name ?? "";

  return (
    <div className="border-t border-border p-3">
      <MenuRoot>
        <MenuTrigger className="flex w-full items-center gap-3 rounded-xl px-2 py-2 text-left hover:bg-surface-3">
          <span aria-hidden className="flex size-8 shrink-0 items-center justify-center rounded-full bg-accent text-xs font-semibold text-accent-contrast">
            {initials(name)}
          </span>
          <span className="min-w-0 flex-1">
            <span className="block truncate text-sm font-medium">{name}</span>
            <span className="flex items-center gap-1.5 truncate text-xs text-muted">
              {me.data?.workspaceName || me.data?.tenant}
              {me.data?.demo && <DemoBadge className="px-1.5 py-0 text-[10px]" />}
            </span>
          </span>
        </MenuTrigger>
        <MenuContent side="top" className="w-60">
          <div className="px-2.5 py-2 text-xs text-muted">{me.data?.email}</div>
          {me.data?.admin && (
            <MenuItem onSelect={() => navigate("/admin")}>
              <Settings2 /> Workspace admin
            </MenuItem>
          )}
          <MenuSeparator />
          <MenuItem onSelect={() => signOut()}>
            <LogOut /> Sign out
          </MenuItem>
        </MenuContent>
      </MenuRoot>
    </div>
  );
}

// For people without admin rights: where connecting tools happens, instead of a missing button
function Explain({ open, onOpenChange, workspace }: { open: boolean; onOpenChange: (o: boolean) => void; workspace: string }) {
  return (
    <Dialog.Root open={open} onOpenChange={onOpenChange}>
      <Dialog.Portal>
        <Dialog.Overlay className="fixed inset-0 z-50 bg-black/40" />
        <Dialog.Content className="fixed left-1/2 top-1/2 z-50 w-[calc(100%-2rem)] max-w-md -translate-x-1/2 -translate-y-1/2 rounded-2xl bg-surface p-6 shadow-xl">
          <Dialog.Title className="text-lg font-semibold">Connecting company tools</Dialog.Title>
          <Dialog.Description asChild>
            <div className="mt-3 space-y-3 text-sm text-muted">
              <p>
                Google Drive, Slack, Confluence and Jira are connected once for the whole company by a workspace admin of{" "}
                {workspace}, in <strong className="text-content">Workspace admin → Connections</strong>.
              </p>
              <p>Your account isn't a workspace admin. Ask your admin to connect the tool; you'll then find its content here, limited to what you can open in that tool.</p>
            </div>
          </Dialog.Description>
          <div className="mt-6 flex justify-end">
            <Dialog.Close className="rounded-xl bg-ink px-4 py-2 text-sm font-medium text-ink-contrast">Got it</Dialog.Close>
          </div>
        </Dialog.Content>
      </Dialog.Portal>
    </Dialog.Root>
  );
}
