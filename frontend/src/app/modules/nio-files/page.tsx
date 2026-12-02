import type { Metadata } from "next";
import { AppSidebar } from "@/components/layout/app-sidebar";
import { TopNavbar } from "@/components/layout/top-navbar";
import { NioFileSharingPanel } from "@/features/nio-file-sharing/NioFileSharingPanel";

export const metadata: Metadata = {
  title: "NIO File Sharing | FITNet",
  description: "Share files through FITNet's non-blocking Java NIO file server.",
};

export default function NioFilesPage() {
  return (
    <main className="theme-bg flex min-h-screen">
      <AppSidebar />
      <section className="flex min-w-0 flex-1 flex-col">
        <TopNavbar title="NIO File Sharing" />
        <div className="min-h-0 flex-1 overflow-y-auto p-4 lg:p-6">
          <div className="rounded-2xl border border-slate-200 bg-white p-5 shadow-sm dark:border-slate-800 dark:bg-slate-900 sm:p-7">
            <p className="text-xs font-bold uppercase tracking-[0.14em] text-[#2563EB]">
              Java NIO · Member 05
            </p>
            <h2 className="mt-2 text-2xl font-bold tracking-tight text-slate-900 dark:text-white">
              Non-blocking File Sharing
            </h2>
            <p className="mt-2 max-w-2xl text-sm leading-6 text-slate-500 dark:text-slate-400">
              Upload and download many files at the same time. One Java NIO <code className="font-mono">Selector</code> thread
              serves every transfer using non-blocking <code className="font-mono">SocketChannel</code>s and{" "}
              <code className="font-mono">ByteBuffer</code>s, so a slow client never holds up anyone else.
            </p>
            <NioFileSharingPanel />
          </div>
        </div>
      </section>
    </main>
  );
}
