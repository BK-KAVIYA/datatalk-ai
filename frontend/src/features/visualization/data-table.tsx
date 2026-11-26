import { useMemo } from 'react'
import { flexRender, getCoreRowModel, getPaginationRowModel, getSortedRowModel, useReactTable, type ColumnDef } from '@tanstack/react-table'
import { ChevronLeft, ChevronRight } from 'lucide-react'
import { Button } from '@/components/ui/button'
import type { QueryResult } from '@/types/api'

export function cellValue(value: unknown) {
  if (value == null) return '—'
  if (typeof value === 'object') return JSON.stringify(value)
  return String(value)
}

export function DataTable({ result }: { result: QueryResult }) {
  const columns = useMemo(() => result.columns.map((name): ColumnDef<Record<string, unknown>> => ({
    id: name,
    header: name,
    accessorFn: (row) => Object.hasOwn(row, name) ? row[name] : null,
    cell: (info) => cellValue(info.getValue()),
  })), [result.columns])
  const table = useReactTable({
    columns,
    data: result.rows,
    getCoreRowModel: getCoreRowModel(),
    getSortedRowModel: getSortedRowModel(),
    getPaginationRowModel: getPaginationRowModel(),
  })

  if (!result.rows.length) return <p className="muted">No rows matched this query.</p>
  return <div>
    <div className="table-scroll">
      <table>
        <thead>{table.getHeaderGroups().map((group) => <tr key={group.id}>{group.headers.map((header) => {
          const sorted = header.column.getIsSorted()
          return <th key={header.id} scope="col" aria-sort={sorted === 'asc' ? 'ascending' : sorted === 'desc' ? 'descending' : 'none'}>
            <button onClick={header.column.getToggleSortingHandler()}>{flexRender(header.column.columnDef.header, header.getContext())}{sorted && <span aria-hidden> {sorted === 'asc' ? '↑' : '↓'}</span>}</button>
          </th>
        })}</tr>)}</thead>
        <tbody>{table.getRowModel().rows.map((row) => <tr key={row.id}>{row.getVisibleCells().map((cell) => <td key={cell.id}>{flexRender(cell.column.columnDef.cell, cell.getContext())}</td>)}</tr>)}</tbody>
      </table>
    </div>
    <div className="table-footer">
      <span>{result.rows.length.toLocaleString()} {result.rows.length === 1 ? 'row' : 'rows'}{result.truncated ? ' · Limit reached' : ''}</span>
      {table.getPageCount() > 1 && <div className="row-actions">
        <Button variant="ghost" size="icon" aria-label="Previous page" onClick={() => table.previousPage()} disabled={!table.getCanPreviousPage()}><ChevronLeft size={17} /></Button>
        <span>Page {table.getState().pagination.pageIndex + 1} of {table.getPageCount()}</span>
        <Button variant="ghost" size="icon" aria-label="Next page" onClick={() => table.nextPage()} disabled={!table.getCanNextPage()}><ChevronRight size={17} /></Button>
      </div>}
    </div>
  </div>
}
