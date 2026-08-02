import { useCallback, useEffect, useMemo, useRef } from 'react';
import { AgGridReact } from 'ag-grid-react';
import type { ColDef, GridApi, GridReadyEvent, ValueFormatterParams } from 'ag-grid-community';
import { gridTheme } from './ag-grid-setup';
import type { TradePrint } from '../lib/protocol';
import type { MarketFeed } from '../store/market-feed';
import { formatPrice, formatSessionTime, formatShares } from '../lib/format';

/**
 * Time and sales: newest print at the top, coloured by the side that initiated the trade.
 *
 * A capped ring buffer rather than the infinite row model. The infinite model exists to page a
 * dataset too large to hold, fetching blocks on demand — but the tape is a live stream with no
 * server-side paging endpoint behind it, and the last five thousand prints are all a human will
 * ever scroll. The ring gives a hard memory bound with no request machinery at all.
 *
 * Rows are the `TradePrint` objects the parser already produced, keyed by their message `seq`.
 * Nothing is copied or wrapped: at ten thousand prints a second, an extra object per row would
 * be ten thousand allocations a second bought for nothing.
 */

export interface TapeGridProps {
  readonly feed: MarketFeed;
}

function timeFormatter(params: ValueFormatterParams<TradePrint, number>): string {
  return params.value === null || params.value === undefined ? '' : formatSessionTime(params.value);
}

function priceFormatter(params: ValueFormatterParams<TradePrint, number>): string {
  return params.value === null || params.value === undefined ? '' : formatPrice(params.value);
}

function sharesFormatter(params: ValueFormatterParams<TradePrint, number>): string {
  return params.value === null || params.value === undefined ? '' : formatShares(params.value);
}

function hiddenFormatter(params: ValueFormatterParams<TradePrint, boolean>): string {
  return params.value === true ? 'H' : '';
}

export function TapeGrid({ feed }: TapeGridProps) {
  const apiRef = useRef<GridApi<TradePrint> | null>(null);

  const columnDefs = useMemo<ColDef<TradePrint>[]>(
    () => [
      { field: 'timestampNanos', headerName: 'Time', valueFormatter: timeFormatter, flex: 1.4 },
      {
        field: 'priceTicks',
        headerName: 'Price',
        valueFormatter: priceFormatter,
        flex: 1,
        type: 'rightAligned',
      },
      {
        field: 'shares',
        headerName: 'Size',
        valueFormatter: sharesFormatter,
        flex: 1,
        type: 'rightAligned',
      },
      { field: 'aggressorSide', headerName: 'Side', flex: 0.7 },
      {
        field: 'hidden',
        headerName: 'Hid',
        valueFormatter: hiddenFormatter,
        // AG Grid infers a cell data type from the data, and a boolean field gets the boolean
        // renderer -- a checkbox, which ignores `valueFormatter` entirely and reads as something
        // the user can toggle. A tape is a record of what happened, not a form.
        cellDataType: 'text',
        flex: 0.5,
        // Hidden executions trade real volume but move no visible level, so they appear here and
        // never in the book. Worth marking rather than hiding.
        headerTooltip: 'Execution against a non-displayed order',
      },
    ],
    [],
  );

  const onGridReady = useCallback(
    (event: GridReadyEvent<TradePrint>) => {
      apiRef.current = event.api;
      feed.attachTapeSink({
        applyTransaction: (transaction) => {
          event.api.applyTransactionAsync(transaction);
        },
        reset: (rows) => {
          event.api.setGridOption('rowData', rows);
        },
      });
    },
    [feed],
  );

  useEffect(() => {
    return () => {
      feed.attachTapeSink(null);
      apiRef.current = null;
    };
  }, [feed]);

  return (
    <div className="grid-panel" data-testid="tape-grid">
      <AgGridReact<TradePrint>
        theme={gridTheme}
        columnDefs={columnDefs}
        onGridReady={onGridReady}
        // The message seq. Unique within a session, and the feed clears the tape if the replay
        // rewinds past prints it still holds, so a backward seek cannot produce a duplicate.
        getRowId={(params) => String(params.data.seq)}
        getRowClass={(params) =>
          params.data?.aggressorSide === 'BUY' ? 'tape-row-buy' : 'tape-row-sell'
        }
        // No sort: order is insertion order, and the feed inserts at the top.
        suppressRowVirtualisation={false}
        animateRows={false}
        suppressCellFocus
        headerHeight={28}
        rowHeight={20}
      />
    </div>
  );
}
