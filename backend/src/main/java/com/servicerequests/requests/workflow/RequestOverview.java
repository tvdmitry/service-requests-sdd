package com.servicerequests.requests.workflow;

import com.servicerequests.auth.access.Account;
import com.servicerequests.auth.access.Account.Role;
import com.servicerequests.auth.access.Accounts;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
class RequestOverview {
  private final Accounts accounts;
  private final RequestStore store;
  private final JdbcClient jdbc;
  private final Clock clock;

  RequestOverview(Accounts accounts, RequestStore store, JdbcClient jdbc, Clock clock) {
    this.accounts = accounts;
    this.store = store;
    this.jdbc = jdbc;
    this.clock = clock;
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Overview read(Account account, RequestQuery.Overview query) {
    // The first read establishes the snapshot and verifies the role in that same snapshot.
    var viewer =
        accounts
            .current(account.id())
            .filter(current -> current.role() == Role.ORG_MANAGER)
            .orElseThrow(
                () -> new AccessDeniedException("Only organization managers can view reports"));
    Instant asOf = clock.instant().truncatedTo(ChronoUnit.MILLIS);
    var rows = store.overviewRows(viewer, query, asOf);

    long all = 0;
    long late = 0;
    var cohorts = new ArrayList<Cohort>();
    for (var month : months(query, asOf)) {
      all += month.openSelected();
      late += month.openLateSelected();
      cohorts.add(month.cohort());
    }
    return new Overview(CreateRequest.timestamp(asOf), rows, new OpenTotals(all, late), cohorts);
  }

  private List<Month> months(RequestQuery.Overview query, Instant asOf) {
    var params = new LinkedHashMap<String, Object>();
    var scope = new StringBuilder(" WHERE true");
    RequestStore.filterProjectAndService(scope, params, query.rows());
    params.put("asOf", OffsetDateTime.ofInstant(asOf, ZoneOffset.UTC));
    params.put("openStatus", query.view() == RequestQuery.View.OPEN ? query.rows().status() : null);
    return jdbc.sql(
            """
            WITH scoped AS (
              SELECT r.id, r.status, r.terminal_at, r.terminal_late, r.initial_promised_due_at,
                  to_char(r.created_at AT TIME ZONE 'UTC', 'YYYY-MM') AS month,
                  %s AS is_open,
                  (%s AND %s) AS is_open_late,
                  extract(epoch FROM r.terminal_at - r.created_at) / 3600 AS terminal_hours
              FROM requests r JOIN services s ON s.id = r.service_id
              %s
            ), events AS (
              SELECT e.request_id,
                  count(*) FILTER (WHERE e.type = 'RETURNED') AS returns,
                  count(*) FILTER (WHERE e.type = 'DUE_APPROVED') AS reschedules
              FROM request_events e JOIN scoped r ON r.id = e.request_id
              WHERE e.type IN ('RETURNED', 'DUE_APPROVED')
              GROUP BY e.request_id
            )
            SELECT month, count(*) AS total,
                count(*) FILTER (WHERE is_open) AS open,
                count(initial_promised_due_at) AS promised,
                count(*) FILTER (WHERE coalesce(terminal_at, :asOf) > initial_promised_due_at)
                    AS after_first_promise,
                count(*) FILTER (WHERE status = 'ACCEPTED') AS accepted,
                count(*) FILTER (WHERE status = 'ACCEPTED' AND terminal_late) AS accepted_late,
                count(*) FILTER (WHERE status = 'REFUSED') AS refused,
                count(*) FILTER (WHERE status = 'REFUSED' AND terminal_late) AS refused_late,
                coalesce(sum(events.returns), 0) AS returns,
                coalesce(sum(events.reschedules), 0) AS reschedules,
                count(*) FILTER (WHERE status = 'ACCEPTED'
                    AND initial_promised_due_at IS NOT NULL AND NOT terminal_late)
                    AS on_time_accepted_with_promise,
                count(*) FILTER (WHERE status = 'ACCEPTED' AND initial_promised_due_at IS NOT NULL)
                    AS accepted_with_promise,
                round((percentile_cont(0.5) WITHIN GROUP (ORDER BY terminal_hours)
                    FILTER (WHERE status = 'ACCEPTED'))::numeric, 1) AS median_accepted_hours,
                round((percentile_cont(0.5) WITHIN GROUP (ORDER BY terminal_hours)
                    FILTER (WHERE status = 'REFUSED'))::numeric, 1) AS median_refused_hours,
                count(*) FILTER (WHERE is_open
                    AND status = coalesce(CAST(:openStatus AS text), status)) AS open_selected,
                count(*) FILTER (WHERE is_open_late
                    AND status = coalesce(CAST(:openStatus AS text), status)) AS open_late_selected
            FROM scoped LEFT JOIN events ON events.request_id = scoped.id
            GROUP BY month ORDER BY month
            """
                .formatted(RequestStore.OPEN, RequestStore.OPEN, RequestStore.DUE_PASSED, scope))
        .params(params)
        .query(
            (row, index) ->
                new Month(
                    new Cohort(
                        row.getString("month"),
                        row.getLong("total"),
                        row.getLong("open"),
                        row.getLong("promised"),
                        row.getLong("after_first_promise"),
                        row.getLong("accepted"),
                        row.getLong("accepted_late"),
                        row.getLong("refused"),
                        row.getLong("refused_late"),
                        row.getLong("returns"),
                        row.getLong("reschedules"),
                        row.getLong("on_time_accepted_with_promise"),
                        row.getLong("accepted_with_promise"),
                        row.getBigDecimal("median_accepted_hours"),
                        row.getBigDecimal("median_refused_hours")),
                    row.getLong("open_selected"),
                    row.getLong("open_late_selected")))
        .list();
  }

  record Overview(
      String asOf,
      RequestViews.Page<RequestViews.Row> rows,
      OpenTotals openTotals,
      List<Cohort> cohorts) {}

  record OpenTotals(long all, long late) {}

  record Cohort(
      String month,
      long total,
      long open,
      long promised,
      long afterFirstPromise,
      long accepted,
      long acceptedLate,
      long refused,
      long refusedLate,
      long returns,
      long reschedules,
      long onTimeAcceptedWithPromise,
      long acceptedWithPromise,
      BigDecimal medianAcceptedHours,
      BigDecimal medianRefusedHours) {}

  private record Month(Cohort cohort, long openSelected, long openLateSelected) {}
}
