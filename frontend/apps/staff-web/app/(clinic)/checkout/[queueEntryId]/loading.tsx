import { Skeleton } from "../../../components/ui/StateViews";

// Fills the blank gap while this route's JS and data load (AppShell's Suspense fallback is null).
export default function Loading() {
  return (
    <main>
      <Skeleton rows={6} />
    </main>
  );
}
