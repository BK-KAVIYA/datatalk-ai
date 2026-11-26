import { useMutation, useQuery } from '@tanstack/react-query'
import { Download, FileText } from 'lucide-react'
import { Link } from 'react-router-dom'
import { EmptyState, Failure, formatDate, Loading, PageHeading } from '@/components/common'
import { Button } from '@/components/ui/button'
import { api } from '@/services/api'
import type { Report } from '@/types/api'
import { downloadReport } from './exports'

export default function ReportsPage() {
  const reports = useQuery({ queryKey: ['reports'], queryFn: ({ signal }) => api<Report[]>('/reports', { signal }) })
  const download = useMutation({ mutationFn: downloadReport })
  return <main className="page-content">
    <PageHeading title="Reports" description="Download previously generated CSV, Excel, and PDF reports." />
    {reports.isPending && <Loading label="Loading report history…" />}
    {reports.isError && <Failure error={reports.error} />}
    {download.isError && <Failure error={download.error} />}
    {reports.data?.length === 0 && <EmptyState icon={FileText} title="No reports yet" description="Export an analytics result to create a report."
      action={<Button asChild variant="outline"><Link to="/">Open analytics</Link></Button>} />}
    {!!reports.data?.length && <div className="list-panel table-scroll"><table>
      <thead><tr><th scope="col">Report</th><th scope="col">Format</th><th scope="col">Created</th><th scope="col">Download</th></tr></thead>
      <tbody>{reports.data.map((report) => <tr key={report.id}>
        <th scope="row">{report.title}</th><td>{report.format}</td><td>{formatDate(report.createdAt)}</td>
        <td><Button variant="outline" size="sm" disabled={download.isPending} onClick={() => download.mutate(report)}><Download size={15} /> Download</Button></td>
      </tr>)}</tbody>
    </table></div>}
  </main>
}
