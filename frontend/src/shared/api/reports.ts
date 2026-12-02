import { request } from "./http";
import type { Page, Row } from "./requests";

export type Cohort = {
  month: string;
  total: number;
  open: number;
  promised: number;
  afterFirstPromise: number;
  accepted: number;
  acceptedLate: number;
  refused: number;
  refusedLate: number;
  returns: number;
  reschedules: number;
  onTimeAcceptedWithPromise: number;
  acceptedWithPromise: number;
  medianAcceptedHours: number | null;
  medianRefusedHours: number | null;
};

type Overview = {
  asOf: string;
  rows: Page<Row>;
  openTotals: { all: number; late: number };
  cohorts: Cohort[];
};

export function loadOverview(query: string, signal: AbortSignal) {
  return request<Overview>(`/api/reports/overview?${query}`, { signal });
}
