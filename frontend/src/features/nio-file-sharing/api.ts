export interface NioFile {
  fileName: string;
  size: number;
  sha256: string;
}

export interface NioStats {
  activeConnections: number;
  activeUploads: number;
  activeDownloads: number;
  peakConcurrentTransfers: number;
  totalConnections: number;
  completedUploads: number;
  completedDownloads: number;
  failedTransfers: number;
  bytesReceived: number;
  bytesSent: number;
  selectorThread: string;
}

const gateway = (process.env.NEXT_PUBLIC_GATEWAY_BASE_URL ?? "http://localhost:8080").replace(/\/$/, "");
const base = `${gateway}/api/nio-files`;
const fileNamePattern = /^[A-Za-z0-9][A-Za-z0-9._ ()\[\],&'-]{0,254}$/;

export const MAX_NIO_UPLOAD_BYTES = 500 * 1024 * 1024;

export function isSafeNioFileName(value: string): boolean {
  return fileNamePattern.test(value) && !/[. ]$/.test(value);
}

async function readError(response: Response): Promise<string> {
  try {
    const body: unknown = await response.json();
    if (body && typeof body === "object" && typeof (body as Record<string, unknown>).error === "string") {
      return (body as { error: string }).error;
    }
  } catch { /* Fall back to a generic message when the Gateway response is not JSON. */ }
  return `NIO file service request failed (HTTP ${response.status}).`;
}

function parseFile(value: unknown): NioFile {
  if (!value || typeof value !== "object") throw new Error("The NIO file service returned invalid metadata.");
  const file = value as Record<string, unknown>;
  if (typeof file.fileName !== "string" || !isSafeNioFileName(file.fileName)
    || typeof file.size !== "number" || !Number.isSafeInteger(file.size) || file.size < 0
    || typeof file.sha256 !== "string" || !/^[a-f0-9]{64}$/.test(file.sha256)) {
    throw new Error("The NIO file service returned invalid file metadata.");
  }
  return { fileName: file.fileName, size: file.size, sha256: file.sha256 };
}

const statKeys = [
  "activeConnections", "activeUploads", "activeDownloads", "peakConcurrentTransfers", "totalConnections",
  "completedUploads", "completedDownloads", "failedTransfers", "bytesReceived", "bytesSent",
] as const;

function parseStats(value: unknown): NioStats {
  if (!value || typeof value !== "object") throw new Error("The NIO file service returned invalid stats.");
  const raw = value as Record<string, unknown>;
  for (const key of statKeys) {
    if (typeof raw[key] !== "number" || !Number.isFinite(raw[key])) {
      throw new Error("The NIO file service returned invalid stats.");
    }
  }
  if (typeof raw.selectorThread !== "string") throw new Error("The NIO file service returned invalid stats.");
  return raw as unknown as NioStats;
}

async function getJson(url: string, signal?: AbortSignal): Promise<unknown> {
  const response = await fetch(url, { signal, cache: "no-store", headers: { Accept: "application/json" } });
  if (!response.ok) throw new Error(await readError(response));
  return response.json();
}

export async function fetchNioFiles(signal?: AbortSignal): Promise<NioFile[]> {
  const body = await getJson(base, signal);
  if (!Array.isArray(body)) throw new Error("The NIO file service returned an invalid list.");
  return body.map(parseFile);
}

export async function fetchNioStats(signal?: AbortSignal): Promise<NioStats> {
  return parseStats(await getJson(`${base}/stats`, signal));
}

export async function uploadNioFile(file: File, signal?: AbortSignal): Promise<NioFile> {
  if (!isSafeNioFileName(file.name)) {
    throw new Error(`"${file.name}": use up to 255 safe ASCII characters without path separators.`);
  }
  if (file.size > MAX_NIO_UPLOAD_BYTES) throw new Error(`"${file.name}" is over the 500 MB limit.`);
  const response = await fetch(base, {
    method: "POST",
    signal,
    headers: { "Content-Type": "application/octet-stream", "X-Filename": file.name },
    body: file,
  });
  if (!response.ok) throw new Error(`"${file.name}": ${await readError(response)}`);
  return parseFile(await response.json());
}

export async function downloadNioFile(fileName: string, signal?: AbortSignal): Promise<Blob> {
  if (!isSafeNioFileName(fileName)) throw new Error("Invalid file name.");
  const response = await fetch(`${base}/download/${encodeURIComponent(fileName)}`, {
    signal,
    headers: { Accept: "application/octet-stream" },
  });
  if (!response.ok) throw new Error(await readError(response));
  return response.blob();
}

export function formatBytes(size: number): string {
  if (size < 1024) return `${size} B`;
  if (size < 1024 * 1024) return `${(size / 1024).toFixed(1)} KB`;
  if (size < 1024 * 1024 * 1024) return `${(size / (1024 * 1024)).toFixed(1)} MB`;
  return `${(size / (1024 * 1024 * 1024)).toFixed(2)} GB`;
}
