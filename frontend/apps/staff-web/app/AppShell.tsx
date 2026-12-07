"use client";

import { Suspense, useEffect, useState } from "react";
import { usePathname } from "next/navigation";
import ClinicNav from "./ClinicNav";
import EntitlementsBanner from "./EntitlementsBanner";
import TenantStatusBanner from "./TenantStatusBanner";
import MaintenanceBanner from "./MaintenanceBanner";
import CriticalBanner from "./CriticalBanner";
import { useClinicTimeZoneBoot } from "./lib/useClinicTimeZone";
import TopBar from "./TopBar";
import DemoWatermark from "./components/setup/DemoWatermark";
import RouteChrome from "./RouteChrome";
import CommandPalette from "./shell/CommandPalette";
import ShellHotkeys from "./shell/ShellHotkeys";
import RouteGate from "./shell/RouteGate";
import HelpPanel from "./shell/HelpPanel";
import TourCard from "./shell/TourCard";
import "./lib/bffShim"; // FEF-009: cookie-mode fetch routing, before any screen calls Core

const COLLAPSE_KEY = "nabd_sidebar_collapsed";

// Owns the one piece of state ClinicNav and TopBar both need (the sidebar collapse toggle
// lives in the top bar, the sidebar it controls is a sibling) — a per-viewer UI preference, so
// localStorage is the right place for it, not anything server-synced.
export default function AppShell({ children }: { children: React.ReactNode }) {
  const [collapsed, setCollapsed] = useState(false);
  useClinicTimeZoneBoot(usePathname()); // FEF-011: clinic timezone into session state at shell boot

  useEffect(() => {
    try {
      // eslint-disable-next-line react-hooks/set-state-in-effect
      setCollapsed(localStorage.getItem(COLLAPSE_KEY) === "1");
    } catch {
      // Private browsing / blocked storage — default (expanded) is fine.
    }
  }, []);

  function toggleCollapsed() {
    setCollapsed((prev) => {
      const next = !prev;
      try {
        localStorage.setItem(COLLAPSE_KEY, next ? "1" : "0");
      } catch {
        // Nothing to persist to — the toggle still works for this page view.
      }
      return next;
    });
  }

  return (
    <div className="appShell">
      <RouteChrome />
      <CommandPalette />
      <ShellHotkeys />
      <HelpPanel />
      {/* FEF-062: the tour lives above the route (survives navigation); it reads ?entry= to defer during a consult. */}
      <Suspense fallback={null}>
        <TourCard />
      </Suspense>
      {/* ClinicNav reads useSearchParams (nursing's deep-linked sidebar items), which requires
          a Suspense boundary or every other page's static prerender breaks. */}
      <Suspense fallback={null}>
        <ClinicNav collapsed={collapsed} />
      </Suspense>
      <div className="appShellContent">
        <DemoWatermark />
        <TopBar collapsed={collapsed} onToggleCollapse={toggleCollapsed} />
        <div className="appShellBody" id="app-body"><CriticalBanner /><MaintenanceBanner /><TenantStatusBanner /><EntitlementsBanner /><RouteGate>{children}</RouteGate></div>
      </div>
    </div>
  );
}
