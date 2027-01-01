/** Full-page navigation (leaving the SPA for the backend or the provider). One seam so tests can observe it without jsdom navigating. */
export const browser = {
  go(url: string): void {
    window.location.assign(url);
  },
  reload(): void {
    window.location.reload();
  },
};
