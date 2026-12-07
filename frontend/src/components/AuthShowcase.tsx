import BrandLogo from './BrandLogo'
import { IconContentGrowth, IconMarketPulse, IconSubscription } from './Icons'

const FEATURES = [
  {
    icon: <IconMarketPulse size={18} />,
    title: '投研与多维估值诊断',
    desc: '大盘实时脉搏、ETF 策略四维锚点与个股长期防夕阳核对，数据口径透明可追溯。',
  },
  {
    icon: <IconSubscription size={18} />,
    title: '个性化 AI 简报矩阵',
    desc: '按关注主题与时刻自动聚合生成，支持企业微信、飞书、钉钉与邮箱多渠道准点投递。',
  },
  {
    icon: <IconContentGrowth size={18} />,
    title: '内容增长与经营协同',
    desc: '一站式追踪短视频账号作品表现、爆款选题改稿与店铺日常经营分析报告。',
  },
]

export default function AuthShowcase() {
  return (
    <aside className="auth-showcase" aria-label="BriefMind 产品能力概览">
      <div className="auth-showcase-top">
        <div className="auth-showcase-brand">
          <BrandLogo className="auth-showcase-logo" title="BriefMind logo" />
          <div className="auth-showcase-wordmark">
            <span className="auth-showcase-name">BriefMind</span>
            <span className="auth-showcase-badge">智能工作台</span>
          </div>
        </div>

        <h2 className="auth-showcase-headline">
          让每日信息流与长期投研决策，清晰可控
        </h2>
        <p className="auth-showcase-lead">
          融合确定性规则引擎与大模型深度解读，把碎片化行情、科技动态与业务指标沉淀为结构化行动参考。
        </p>

        <div className="auth-feature-list">
          {FEATURES.map(item => (
            <div key={item.title} className="auth-feature-item">
              <div className="auth-feature-icon">{item.icon}</div>
              <div className="auth-feature-body">
                <h3>{item.title}</h3>
                <p>{item.desc}</p>
              </div>
            </div>
          ))}
        </div>
      </div>

      <div className="auth-showcase-footer">
        <span className="auth-pill-dot" />
        <span>规则引擎 + DeepSeek 双核驱动</span>
        <span className="auth-pill-sep">·</span>
        <span>深浅双主题自适应</span>
      </div>
    </aside>
  )
}
