import { useMutation, useQueryClient } from '@tanstack/react-query'
import { Download } from 'lucide-react'
import { useState } from 'react'
import { Failure } from '@/components/common'
import { Button } from '@/components/ui/button'
import { api, download, json } from '@/services/api'
import type { Report, ReportFormat } from '@/types/api'

const extensions: Record<ReportFormat, string> = { CSV: 'csv', EXCEL: 'xlsx', PDF: 'pdf' }

export function downloadReport(report: Report) {
  const basename = report.title.replace(/[^\p{L}\p{N}_ -]+/gu, '').trim().slice(0, 80) || 'datatalk-report'
  return download('/reports/' + report.id + '/download', basename + '.' + extensions[report.format])
}

export function ExportActions({ queryId }: { queryId: string }) {
  const cache = useQueryClient()
  const [format, setFormat] = useState<ReportFormat>('CSV')
  const exportReport = useMutation({
    mutationFn: async () => {
      const report = await api<Report>('/reports/generate', json('POST', { queryId, format }))
      void cache.invalidateQueries({ queryKey: ['reports'] })
      await downloadReport(report)
    },
  })
  return <div>
    <div className="row-actions">
      <select aria-label="Report format" value={format} onChange={(event) => setFormat(event.target.value as ReportFormat)}>
        <option value="CSV">CSV</option><option value="EXCEL">Excel</option><option value="PDF">PDF</option>
      </select>
      <Button variant="outline" size="sm" disabled={exportReport.isPending} onClick={() => exportReport.mutate()}><Download size={15} />{exportReport.isPending ? 'Exporting…' : 'Export'}</Button>
    </div>
    {exportReport.isError && <Failure error={exportReport.error} />}
  </div>
}
