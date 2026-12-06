"use client";

import { useSyncExternalStore } from "react";
import { PHONE_MAX_WIDTH } from "./phoneModel";

const query = `(max-width: ${PHONE_MAX_WIDTH}px)`;
const subscribe = (cb: () => void) => {
  const m = window.matchMedia(query);
  m.addEventListener("change", cb);
  return () => m.removeEventListener("change", cb);
};
/** CLN-009: true on a phone-width viewport (the same 430 px breakpoint as the consult CSS); false on the server. */
export const usePhone = () => useSyncExternalStore(subscribe, () => window.matchMedia(query).matches, () => false);
