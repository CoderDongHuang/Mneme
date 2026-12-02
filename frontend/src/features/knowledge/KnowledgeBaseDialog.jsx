import { ArrowUpRight } from 'lucide-react'
import { t } from '../../i18n'
import { Modal, FeedbackBlock } from '../../components/ui'

export default function KnowledgeBaseDialog({ dialogOpen, baseBusy, setDialogOpen, createBase, baseMutation, form, setForm, verifyBaseMutation, error, basesUnavailable }) {
  return (
      <Modal open={dialogOpen} title={t("新建资料库")} busy={baseBusy} onClose={() => setDialogOpen(false)}>
          <form
            className="kb-dialog"
            onSubmit={createBase}
            onMouseDown={(event) => event.stopPropagation()}
          >
            <label>
              <span>{t("名称")}</span>
              <input
                autoFocus
                required
                maxLength={100}
                disabled={Boolean(baseMutation)}
                value={form.name}
                onChange={(event) =>
                  setForm({ ...form, name: event.target.value })
                }
                placeholder={t("例如：机器学习基础")}
              />
            </label>
            <label>
              <span>{t("说明")}</span>
              <textarea
                rows={4}
                disabled={Boolean(baseMutation)}
                value={form.description}
                onChange={(event) =>
                  setForm({ ...form, description: event.target.value })
                }
                placeholder={t("记录资料范围与学习目标")}
              />
            </label>
            {baseMutation && <><FeedbackBlock error={baseMutation.kind === 'create' ? t('创建结果尚未确认，请先核对资料库。') : t('删除结果尚未确认，请先核对删除结果。')} /><button type="button" disabled={baseBusy} onClick={verifyBaseMutation}>{t('核对资料库')}</button></>}
            {error && !baseMutation && <p role="alert" className="page-error">{error}</p>}
            <button className="dialog-submit" disabled={baseBusy || basesUnavailable || Boolean(baseMutation)}>
              {baseBusy ? t("正在创建…") : t("创建资料库")}
              <ArrowUpRight size={17} />
            </button>
          </form>
      </Modal>
  );
}
