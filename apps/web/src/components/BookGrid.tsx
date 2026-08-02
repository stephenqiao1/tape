import { useCallback, useEffect, useMemo, useRef } from 'react';
import { AgGridReact } from 'ag-grid-react';
import type {
  CellClassParams,
  ColDef,
  GridApi,
  GridReadyEvent,
  ValueFormatterParams,
} from 'ag-grid-community';
import { gridTheme } from './ag-grid-setup';
import type { BookRow } from '../lib/book';
import type { MarketFeed } from '../store/market-feed';
import { formatPrice, formatShares } from '../lib/format';

/**
 * The level 2 ladder: asks descending above bids descending, twenty rows at the default depth.
 *
 * Fed entirely by transaction. The component renders once and then never re-renders — there is
 * no `rowData` prop and no React state in the update path, because at 1000x the ladder changes
 * twenty times a second and reconciliation is not free.
 *
 * ## Why one sort holds the ladder together
 *
 * The rows are keyed by price and the price column is sorted descending, which is enough to keep
 * asks above bids with the touch in the middle — but only because the engine refuses to produce
 * a crossed book, so every ask is above every bid. That invariant is what lets arbitrary
 * transactions land in the right place with no index arithmetic on the client.
 */

const FLASH_MILLIS = 400;
const FADE_MILLIS = 700;

export interface BookGridProps {
  readonly feed: MarketFeed;
}

function priceFormatter(params: ValueFormatterParams<BookRow, number>): string {
  return params.value === null || params.value === undefined ? '' : formatPrice(params.value);
}

function sharesFormatter(params: ValueFormatterParams<BookRow, number>): string {
  return params.value === null || params.value === undefined ? '' : formatShares(params.value);
}

/**
 * Orders resting at a level, which the protocol does not carry.
 *
 * `BookLevel` on the wire is `{ priceTicks, shares }`: the engine's `BookSnapshot` aggregates
 * each level to a single size, and no count survives that. Showing a dash is the honest answer —
 * the alternative would be a number invented on the client and read as fact on a trading screen.
 */
function orderCountFormatter(params: ValueFormatterParams<BookRow, number | null>): string {
  return params.value === null || params.value === undefined ? '—' : String(params.value);
}

function isUp(params: CellClassParams<BookRow>): boolean {
  return params.data?.dir === 'up';
}

function isDown(params: CellClassParams<BookRow>): boolean {
  return params.data?.dir === 'down';
}

export function BookGrid({ feed }: BookGridProps) {
  const apiRef = useRef<GridApi<BookRow> | null>(null);

  const columnDefs = useMemo<ColDef<BookRow>[]>(
    () => [
      {
        field: 'priceTicks',
        headerName: 'Price',
        valueFormatter: priceFormatter,
        // The ladder's order. See the note above on why a single descending sort is sufficient.
        sort: 'desc',
        flex: 1,
        type: 'rightAligned',
      },
      {
        field: 'shares',
        headerName: 'Size',
        valueFormatter: sharesFormatter,
        // AG Grid supplies the flash and its retrigger; `book-size-up`/`-down` only decide the
        // colour, and are inert unless the flash class is also present. See grids.css.
        enableCellChangeFlash: true,
        cellClassRules: {
          'book-size-up': isUp,
          'book-size-down': isDown,
        },
        flex: 1,
        type: 'rightAligned',
      },
      {
        field: 'cumulative',
        headerName: 'Cumulative',
        valueFormatter: sharesFormatter,
        flex: 1,
        type: 'rightAligned',
      },
      {
        field: 'orderCount',
        headerName: 'Orders',
        valueFormatter: orderCountFormatter,
        flex: 1,
        type: 'rightAligned',
      },
    ],
    [],
  );

  const onGridReady = useCallback(
    (event: GridReadyEvent<BookRow>) => {
      apiRef.current = event.api;
      feed.attachBookSink({
        // Async: AG Grid batches transactions that arrive inside one of its own windows, so a
        // burst of frames between paints costs one render pass rather than one per frame.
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
      // Detach before the grid api goes away, or the feed would push into a destroyed grid.
      feed.attachBookSink(null);
      apiRef.current = null;
    };
  }, [feed]);

  return (
    <div className="grid-panel" data-testid="book-grid">
      <AgGridReact<BookRow>
        theme={gridTheme}
        columnDefs={columnDefs}
        onGridReady={onGridReady}
        getRowId={(params) => params.data.id}
        rowClass="book-row"
        getRowClass={(params) => (params.data?.side === 'BUY' ? 'book-row-bid' : 'book-row-ask')}
        // Twenty rows never leave the viewport, so virtualisation neither helps nor hurts here;
        // it is left on (the default) so a deeper book does not silently start rendering
        // hundreds of rows.
        suppressRowVirtualisation={false}
        cellFlashDuration={FLASH_MILLIS}
        cellFadeDuration={FADE_MILLIS}
        animateRows={false}
        suppressCellFocus
        headerHeight={28}
        rowHeight={22}
      />
    </div>
  );
}
