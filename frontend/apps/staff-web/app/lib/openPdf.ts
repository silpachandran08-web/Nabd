/** Opens a PDF answer in a new tab for viewing or printing (shared by the consult and lab features). */
export async function openPdf(get: () => Promise<Blob>): Promise<boolean> {
  try {
    const url = URL.createObjectURL(await get());
    window.open(url, "_blank", "noopener");
    setTimeout(() => URL.revokeObjectURL(url), 60_000);
    return true;
  } catch { return false; }
}
