import type { NextConfig } from "next";
import { NO_STORE, STATIC_HEADERS } from "./app/lib/security";

// same base as app/lib/patientApi.ts API_BASE
const API_BASE = (process.env.NEXT_PUBLIC_PATIENT_API_BASE_URL ?? "http://localhost:8080/v1").replace(/\/$/, "");

const nextConfig: NextConfig = {
  poweredByHeader: false,
  // IDC-025: each facility's notice lives at /privacy/<facility-slug>; Core renders the current version, history and grievance officer (query, e.g. ?lang=hi, is kept).
  async redirects() {
    return [{ source: "/privacy/:slug([a-z0-9-]{2,80})", destination: `${API_BASE}/public/notices/:slug`, permanent: false }];
  },
  async headers() {
    return [
      { source: "/:path*", headers: Object.entries(STATIC_HEADERS).map(([key, value]) => ({ key, value })) },
      // Every page and API response is no-store. Hashed build assets (/_next/static, /_next/image) are not PHI and keep Next's immutable caching: on 3G a repeat visit must not re-download the JS.
      { source: "/((?!_next/static|_next/image).*)", headers: [{ key: "Cache-Control", value: NO_STORE }] },
    ];
  },
};

export default nextConfig;
