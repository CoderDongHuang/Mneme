import { t } from '../../i18n'
import { FeedbackBlock, Modal } from '../../components/ui'

export default function QuizCreateModal({
  open, setOpen, busy, error, generationPending, generationChecked,
  setGenerationChecked, setGenerationPending, quizRead, quizzes,
  baseRead, bases, form, setForm, submissionPending, generate,
}) {
  return (
    <Modal open={open} title={t('创建知识测验')} busy={busy} onClose={() => setOpen(false)}>
      <form className="form-stack" onSubmit={e => { e.preventDefault(); void generate() }}>
        <FeedbackBlock error={error} />
        {generationPending && <section aria-label={t('核对测验列表')}>
          <p>{t('创建结果尚未确认。请先核对最新列表，再决定是否重新创建；重新创建可能产生另一份测验。')}</p>
          <button type="button" disabled={busy || quizRead.loading} onClick={async () => {
            setGenerationChecked(false)
            const items = await quizRead.refresh()
            if (items !== undefined) setGenerationChecked(true)
          }}>{t('核对测验列表')}</button>
          {quizRead.error && <p role="alert">{t('测验列表加载失败，请重试。')}</p>}
          {generationChecked && <>
            <ul>{(quizzes || []).map(quiz => <li key={quiz.id}>{quiz.title}</li>)}</ul>
            <button type="button" onClick={() => { setGenerationPending(false); setGenerationChecked(false) }}>{t('已核实，继续操作')}</button>
          </>}
        </section>}
        <section aria-label={t('测验资料库')} aria-busy={baseRead.loading}>
          {baseRead.loading && <p role="status">{t('正在读取资料库…')}</p>}
          <FeedbackBlock error={baseRead.error ? t('测验资料库加载失败，请重试。') : ''} onRetry={baseRead.error && !busy ? baseRead.refresh : undefined} />
          {bases !== null && !baseRead.loading && !baseRead.error && !bases.length && <p>{t('暂无可用于测验的资料库。')}</p>}
          <label>{t('资料库')}
            <select required value={form.kb_id ?? String(bases?.[0]?.id || '')} onChange={e => setForm({ ...form, kb_id: e.target.value })}>
              <option value="">{t('选择资料库')}</option>
              {(bases || []).map(base => <option key={base.id} value={base.id}>{base.name}</option>)}
            </select>
          </label>
        </section>
        <label>{t('测验主题')}<input required maxLength={200} value={form.topic} onChange={e => setForm({ ...form, topic: e.target.value })} /></label>
        <p className="muted">{t('根据资料生成测验。模型不可用时会生成本地规则题，并标明来源与原因。')}</p>
        <button className="primary-button" disabled={busy || submissionPending || generationPending || baseRead.loading || !!baseRead.error || !bases?.length}>
          {busy ? t('生成中…') : t('生成题目')}
        </button>
      </form>
    </Modal>
  )
}
