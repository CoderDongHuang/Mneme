import { t } from '../../i18n'
import { StatusPill } from '../../components/ui'

export default function QuizGeneration({ generation }) {
  const reasons = {
    timeout: t('模型请求超时'),
    service_unavailable: t('模型服务不可用'),
    invalid_json: t('模型响应格式无效'),
    invalid_questions: t('模型题目结构无效'),
    model_error: t('模型生成失败'),
    demo_mode: t('演示模式'),
    processing_disabled: t('云端处理已关闭'),
  }
  if (generation?.source === 'model') return <StatusPill>{t('模型生成')}</StatusPill>
  if (generation?.source === 'local_fallback') return <div role="status">
    <StatusPill tone="warning">{t('本地回退')}</StatusPill>
    <p className="muted">{t('已根据资料生成规则题。原因：{0}。', [reasons[generation.error_code] || t('模型生成失败')])}</p>
  </div>
  return <p className="muted">{t('历史测验的生成来源未记录。')}</p>
}
