// ADM-053: the tagged click-to-WhatsApp link form's rules and the request built from it. Pure, no I/O. Same limits as the server.
export const CHANNELS = ["instagram", "tiktok", "snapchat", "other"] as const;
export type Channel = (typeof CHANNELS)[number];

export type CampaignLink = { id: string; channel: Channel; tag: string; promoCode: string | null; url: string; qrPngUrl: string | null; createdAt: string };
export type Draft = { channel: Channel | ""; tag: string; promo: string };
export type DraftProblem = "channel" | "tag" | "promo";

const TAG = /^[A-Za-z0-9][A-Za-z0-9-]{1,23}$/;
const PROMO = /^[A-Za-z0-9]{3,20}$/;

export const emptyDraft: Draft = { channel: "", tag: "", promo: "" };

/** The first rule the draft breaks, or null. The promo code is optional. */
export function draftProblem(d: Draft): DraftProblem | null {
  if (d.channel === "") return "channel";
  if (!TAG.test(d.tag.trim())) return "tag";
  if (d.promo.trim() !== "" && !PROMO.test(d.promo.trim())) return "promo";
  return null;
}

export function toRequest(d: Draft): { channel: Channel; tag: string; promoCode?: string } {
  const promo = d.promo.trim();
  return { channel: d.channel as Channel, tag: d.tag.trim(), ...(promo ? { promoCode: promo } : {}) };
}
