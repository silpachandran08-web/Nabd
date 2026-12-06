// ACC-050: server-side read of a clinic's public booking page.
import { findApi, SLUG, type SiteView } from "./findApi";

/** An unknown, unpublished or malformed slug is one answer. */
export async function loadSite(slug: string): Promise<SiteView | null> {
  if (!SLUG.test(slug)) return null;
  try { return await findApi().site(slug); } catch { return null; }
}
