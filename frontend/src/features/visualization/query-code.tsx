import Editor, { loader } from '@monaco-editor/react'
import * as monaco from 'monaco-editor/esm/vs/editor/editor.api.js'
import 'monaco-editor/esm/vs/basic-languages/sql/sql.contribution.js'
import EditorWorker from 'monaco-editor/esm/vs/editor/editor.worker.js?worker'
import { useWorkspace } from '@/stores/workspace'

Object.assign(globalThis, { MonacoEnvironment: { getWorker: () => new EditorWorker() } })
loader.config({ monaco })

export default function QueryCode({ value, language }: { value: string; language: string }) {
  const theme = useWorkspace((state) => state.theme)
  return <Editor language={language} value={value} height={Math.min(360, Math.max(95, 40 + value.split('\n').length * 20))}
    theme={theme === 'dark' ? 'vs-dark' : 'light'}
    loading={<pre>{value}</pre>}
    options={{ readOnly: true, domReadOnly: true, minimap: { enabled: false }, scrollBeyondLastLine: false, automaticLayout: true, wordWrap: 'on', lineNumbers: 'off', folding: false, renderLineHighlight: 'none', padding: { top: 12, bottom: 12 }, ariaLabel: language === 'sql' ? 'Generated SQL' : 'Generated query' }} />
}
