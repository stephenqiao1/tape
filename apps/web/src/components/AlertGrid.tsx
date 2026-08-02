import { useCallback, useMemo } from 'react';
import { AgGridReact } from 'ag-grid-react';
import type {
  ColDef,
  RowClassParams,
  RowClickedEvent,
  ValueFormatterParams,
} from 'ag-grid-community';
import { gridTheme } from './ag-grid-setup';
import { useReplayStore } from '../store/replay-store';
import { formatSessionTime } from '../lib/format';
import type { Alert } from '../lib/alerts';

/**
 * The surveillance review queue: every alert the batch scan found, sortable.
 *
 * Clicking one seeks the replay to just before the pattern began and pauses, because the only way
 * to judge one of these is to watch the book at that moment. The detectors find *shapes*, and
 * every shape has a legitimate explanation -- so the alert is the start of a review, not its
 * conclusion.
 *
 * Unlike the book and the tape this grid is bound to React state. It is loaded once per session
 * and is a few hundred rows, so none of the reasoning that keeps market data out of React applies.
 */

/** How far before the pattern to land, so its opening messages are on screen rather than behind. */
export const SEEK_LEAD_NANOS = 500_000_000;

export interface AlertGridProps {
  readonly onSelect: (alert: Alert) => void;
}

function timeFormatter(params: ValueFormatterParams<Alert, number>): string {
  return params.value === null || params.value === undefined ? '' : formatSessionTime(params.value);
}

function durationFormatter(params: ValueFormatterParams<Alert, number>): string {
  const alert = params.data;
  if (alert === undefined) {
    return '';
  }
  const millis = Math.round((alert.timestampEndNanos - alert.timestampStartNanos) / 1_000_000);
  return millis >= 1000 ? `${(millis / 1000).toFixed(1)}s` : `${String(millis)}ms`;
}

function messagesFormatter(params: ValueFormatterParams<Alert, number>): string {
  const alert = params.data;
  return alert === undefined ? '' : String(alert.seqEnd - alert.seqStart + 1);
}

/**
 * The generated explanation, or the reason there is none.
 *
 * Three distinguishable states, all rendered. An em dash for "nothing has looked at this" and a
 * spelled-out reason for "something tried and failed" — collapsing them would hide the difference
 * between an un-narrated session and an unreachable vendor, which are very different things to
 * do something about.
 */
function narrativeText(alert: Alert | undefined): string {
  if (alert?.narrative === undefined) {
    return '—';
  }
  return alert.narrative.status === 'UNAVAILABLE'
    ? `narrative unavailable — ${alert.narrative.detail}`
    : alert.narrative.text;
}

export function AlertGrid({ onSelect }: AlertGridProps) {
  const alerts = useReplayStore((state) => state.alerts);
  const selectedAlertId = useReplayStore((state) => state.selectedAlertId);

  const columnDefs = useMemo<ColDef<Alert>[]>(
    () => [
      {
        field: 'timestampStartNanos',
        headerName: 'Time',
        valueFormatter: timeFormatter,
        // Chronological by default: a review queue is read forward through the day.
        sort: 'asc',
        flex: 1.3,
      },
      { field: 'detector', headerName: 'Detector', flex: 1.5 },
      { field: 'severity', headerName: 'Severity', flex: 1 },
      {
        field: 'timestampEndNanos',
        headerName: 'Span',
        valueFormatter: durationFormatter,
        flex: 0.8,
        type: 'rightAligned',
      },
      {
        field: 'seqEnd',
        headerName: 'Msgs',
        valueFormatter: messagesFormatter,
        flex: 0.8,
        type: 'rightAligned',
      },
      { field: 'summary', headerName: 'Summary', flex: 3, tooltipField: 'summary' },
      {
        colId: 'narrative',
        headerName: 'Narrative',
        // A value getter rather than a field: the text lives one level down, and half the rows
        // have no narrative at all.
        valueGetter: (params) => narrativeText(params.data),
        cellClassRules: {
          'alert-narrative-missing': (params) =>
            params.data?.narrative === undefined || params.data.narrative.status === 'UNAVAILABLE',
        },
        flex: 4,
      },
    ],
    [],
  );

  const onRowClicked = useCallback(
    (event: RowClickedEvent<Alert>) => {
      if (event.data !== undefined) {
        onSelect(event.data);
      }
    },
    [onSelect],
  );

  return (
    <div className="grid-panel" data-testid="alert-grid">
      <AgGridReact<Alert>
        theme={gridTheme}
        rowData={alerts as Alert[]}
        columnDefs={columnDefs}
        getRowId={(params) => String(params.data.id)}
        onRowClicked={onRowClicked}
        getRowClass={(params: RowClassParams<Alert>) => {
          const classes = [`alert-row-${params.data?.severity.toLowerCase() ?? 'info'}`];
          if (params.data?.id === selectedAlertId) {
            classes.push('alert-row-selected');
          }
          return classes;
        }}
        defaultColDef={{ sortable: true, resizable: true }}
        suppressRowVirtualisation={false}
        animateRows={false}
        suppressCellFocus
        headerHeight={28}
        rowHeight={22}
      />
    </div>
  );
}
