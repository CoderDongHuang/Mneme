import { useState } from 'react'
import { endpoints } from '../../api/client'
import { useSerialPoll } from '../../hooks/useSerialPoll'
import { t } from '../../i18n'

function useOperationsRead(read, token) {
  const [state, setState] = useState({ data: null, loading: true, error: '' })
  const refresh = useSerialPoll(async ({ signal, current }) => {
    setState(old => ({ ...old, loading: true, error: '' }))
    try {
      const data = await read(token, { signal })
      if (current()) setState({ data, loading: false, error: '' })
    } catch (error) {
      if (current()) setState(old => ({ ...old, loading: false, error: error.message || t('请求失败') }))
    }
  }, { interval: 30000 })
  return { ...state, refresh }
}

// The credential-keyed content unmounts on lock/change. Each independent serial
// reader aborts and rejects late results; a slow snapshot never blocks audit.
export function useOperationsData(token) {
  const snapshot = useOperationsRead(endpoints.adminOperations, token)
  const audit = useOperationsRead(endpoints.adminAudit, token)
  return { snapshot, audit, refresh: () => { snapshot.refresh(); audit.refresh() } }
}
