import { t, useI18n } from '../i18n'
import { statusLabel } from '../utils/statuses'
import { StatusPill } from './ui'

const successStatuses = new Set(['ready', 'done', 'completed', 'success', 'active'])
const warningStatuses = new Set(['parsing', 'processing', 'pending', 'queued', 'retry', 'partial', 'index_pending', 'index_repairing', 'cancelling'])
const dangerStatuses = new Set(['failed', 'delete_failed', 'down', 'degraded'])

function statusTone(status) {
  if (successStatuses.has(status)) return 'success'
  if (warningStatuses.has(status)) return 'warning'
  if (dangerStatuses.has(status)) return 'danger'
  return 'neutral'
}

export default function StatusBadge({ status }) {
  useI18n();
  return <StatusPill tone={statusTone(status)}>{t(statusLabel(status, 'document'))}</StatusPill>
}
