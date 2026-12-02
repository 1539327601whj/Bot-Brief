import dayjs from 'dayjs'
import customParseFormat from 'dayjs/plugin/customParseFormat'
import timezone from 'dayjs/plugin/timezone'
import utc from 'dayjs/plugin/utc'
import 'dayjs/locale/zh-cn'

dayjs.extend(utc)
dayjs.extend(timezone)
dayjs.extend(customParseFormat)
dayjs.tz.setDefault('Asia/Shanghai')
dayjs.locale('zh-cn')

const NAIVE_FORMATS = [
  'YYYY-MM-DD HH:mm:ss',
  'YYYY-MM-DDTHH:mm:ss',
  'YYYY-MM-DDTHH:mm:ss.SSS',
  'YYYY-MM-DD',
]

const EXPLICIT_TZ_PATTERN = /(?:Z|[+-]\d{2}:?\d{2})$/i

function pad(value: number) {
  return String(value).padStart(2, '0')
}

const invalidDate = () => dayjs('invalid')

export function parseBeijing(value?: string | number | Date | number[] | null) {
  if (value == null || value === '') return invalidDate()
  if (Array.isArray(value) && value.length >= 3) {
    const [year, month, day, hour = 0, minute = 0, second = 0] = value
    return dayjs.tz(
      `${year}-${pad(month)}-${pad(day)} ${pad(hour)}:${pad(minute)}:${pad(second)}`,
      'Asia/Shanghai'
    )
  }
  if (typeof value === 'string') {
    const trimmed = value.trim()
    if (EXPLICIT_TZ_PATTERN.test(trimmed)) {
      const parsed = dayjs(trimmed)
      return parsed.isValid() ? parsed.tz('Asia/Shanghai') : invalidDate()
    }
    for (const format of NAIVE_FORMATS) {
      const parsed = dayjs(trimmed, format, true)
      if (parsed.isValid()) return parsed.tz('Asia/Shanghai', true)
    }
  }
  const loose = dayjs(value as string | number | Date)
  return loose.isValid() ? loose : invalidDate()
}

export default dayjs
