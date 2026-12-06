import { Skeleton } from "../../../components/ui/StateViews";
import styles from "./aggregator.module.css";

export default function Loading() {
  return (
    <main className={styles.page}>
      <Skeleton rows={6} label="Loading" />
    </main>
  );
}
