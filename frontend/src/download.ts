import type { Downloaded } from './http';

/** Hands a downloaded file to the browser's save flow. The temporary object URL is always released. */
export function saveDownloaded(file: Downloaded, fallbackName: string): void {
  const url = URL.createObjectURL(file.blob);
  try {
    const link = document.createElement('a');
    link.href = url;
    link.download = file.filename ?? fallbackName;
    link.rel = 'noopener';
    document.body.appendChild(link);
    link.click();
    link.remove();
  } finally {
    URL.revokeObjectURL(url);
  }
}
