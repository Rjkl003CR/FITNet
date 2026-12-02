"use client";

import { Plus, Search } from "lucide-react";
import { useMemo, useState } from "react";
import type { Conversation } from "@/types/chat";
import { UserAvatar } from "@/components/ui/user-avatar";

interface ConversationListProps {
  conversations: Conversation[];
  activeId: string;
  onSelect: (id: string) => void;
  onStartConversation: (recipientId: string) => void;
  onJoinGroup: (groupId: string) => void;
}

export function ConversationList({ conversations, activeId, onSelect, onStartConversation, onJoinGroup }: ConversationListProps) {
  const [query, setQuery] = useState("");
  const [composerOpen, setComposerOpen] = useState(false);
  const [conversationMode, setConversationMode] = useState<"direct" | "group">("direct");
  const [targetId, setTargetId] = useState("");
  const filtered = useMemo(() => conversations.filter((item) => item.name.toLowerCase().includes(query.toLowerCase())), [conversations, query]);
  return (
    <aside className="hidden min-h-0 flex-col border-r border-slate-200 bg-white dark:border-slate-800 dark:bg-slate-900 md:flex">
      <div className="border-b border-slate-100 p-5">
        <div className="mb-5 flex items-center justify-between">
          <p className="text-base font-bold text-slate-950 dark:text-white">Messages</p>
          <button type="button" aria-label="New conversation" title="New conversation" onClick={() => setComposerOpen(!composerOpen)} className="flex h-9 w-9 items-center justify-center rounded-lg bg-blue-50 text-blue-700 transition hover:bg-blue-100 dark:bg-blue-950/40 dark:text-blue-300"><Plus size={17} /></button>
        </div>
        {composerOpen && <form onSubmit={(event) => { event.preventDefault(); const id = targetId.trim(); if (!id) return; if (conversationMode === "group") onJoinGroup(id); else onStartConversation(id); setTargetId(""); setComposerOpen(false); }} className="theme-selected theme-border mb-3 rounded-xl border p-3"><p className="theme-text text-xs font-semibold">New conversation</p><label className="theme-text-secondary mt-2 block text-[11px]">Conversation type<select value={conversationMode} onChange={(event) => setConversationMode(event.target.value as "direct" | "group")} className="theme-input theme-border theme-text mt-1 w-full rounded-lg border px-2.5 py-2 text-xs"><option value="direct">Direct message</option><option value="group">Join group</option></select></label><p className="theme-text-secondary mt-2 text-[11px] leading-5">{conversationMode === "group" ? "Enter the group ID to join its messages." : "Enter a user ID to start a direct message."}</p><div className="mt-3 flex gap-2"><input autoFocus value={targetId} onChange={(event) => setTargetId(event.target.value)} placeholder={conversationMode === "group" ? "e.g. net-lab" : "e.g. student02"} aria-label={conversationMode === "group" ? "Group ID" : "Recipient user ID"} className="theme-input theme-border theme-text min-w-0 flex-1 rounded-lg border px-2.5 py-2 text-xs outline-none" /><button type="submit" disabled={!targetId.trim()} className="theme-primary rounded-lg px-3 text-xs font-semibold transition disabled:cursor-not-allowed disabled:opacity-50">{conversationMode === "group" ? "Join" : "Start"}</button></div></form>}
        <label className="flex h-10 items-center gap-2 rounded-lg border border-slate-200 bg-slate-50 px-3 text-slate-500 ring-1 ring-transparent focus-within:border-blue-400 focus-within:ring-blue-100 dark:border-slate-700 dark:bg-slate-950 dark:text-slate-400">
          <Search size={16} /><input value={query} onChange={(event) => setQuery(event.target.value)} placeholder="Search conversations" className="min-w-0 flex-1 bg-transparent text-sm text-slate-900 outline-none placeholder:text-slate-500 dark:text-slate-100" />
        </label>
      </div>
      <div className="min-h-0 flex-1 overflow-y-auto p-3">
        <p className="mb-2 px-2 text-[10px] font-bold uppercase tracking-[0.16em] text-slate-500 dark:text-slate-400">Chats</p>
        {filtered.map((conversation) => (
          <button key={conversation.id} onClick={() => onSelect(conversation.id)} className={`mb-1 flex w-full items-center gap-3 rounded-xl p-3 text-left transition ${activeId === conversation.id ? "bg-blue-50 dark:bg-blue-950/40" : "hover:bg-slate-50 dark:hover:bg-slate-800"}`}>
            <UserAvatar initials={conversation.initials} color={conversation.color} status={conversation.type === "direct" ? conversation.status : undefined} />
            <span className="min-w-0 flex-1"><span className={`block truncate text-xs font-semibold ${activeId === conversation.id ? "text-violet-900" : "text-slate-800"}`}>{conversation.name}</span><span className="mt-1 block truncate text-[11px] text-slate-400">{conversation.preview}</span></span>
            <span className="self-stretch text-right"><span className="block text-[10px] text-slate-400">{conversation.timestamp}</span>{conversation.unreadCount > 0 && <span className="theme-primary mt-2 inline-flex h-5 min-w-5 items-center justify-center rounded-full px-1.5 text-[10px] font-bold">{conversation.unreadCount}</span>}</span>
          </button>
        ))}
        {filtered.length === 0 && <p className="px-2 py-8 text-center text-xs text-slate-400">No conversations found</p>}
      </div>
    </aside>
  );
}
