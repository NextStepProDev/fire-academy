import i18n from 'i18next'
import { initReactI18next } from 'react-i18next'
import { fixOrphans } from './utils/typography'

import commonPl from './locales/pl/common.json'
import authPl from './locales/pl/auth.json'
import settingsPl from './locales/pl/settings.json'
import errorsPl from './locales/pl/errors.json'
import eventsPl from './locales/pl/events.json'
import adminPl from './locales/pl/admin.json'
import accountPl from './locales/pl/account.json'
import marketingPl from './locales/pl/marketing.json'
import calendarPl from './locales/pl/calendar.json'

// Polish typography for every translation, `<Trans>` included — it builds its
// elements itself, out of the JSX runtime's reach (see src/utils/typography.ts).
const typography = {
  type: 'postProcessor' as const,
  name: 'typography',
  process: (value: string) => fixOrphans(value),
}

i18n
  .use(initReactI18next)
  .use(typography)
  .init({
    resources: {
      pl: { common: commonPl, auth: authPl, settings: settingsPl, errors: errorsPl, events: eventsPl, admin: adminPl, account: accountPl, marketing: marketingPl, calendar: calendarPl },
    },
    lng: 'pl',
    postProcess: ['typography'],
    fallbackLng: 'pl',
    defaultNS: 'common',
    ns: ['common', 'auth', 'settings', 'errors', 'events', 'admin', 'account', 'marketing', 'calendar'],
    interpolation: { escapeValue: false },
  })

export default i18n
