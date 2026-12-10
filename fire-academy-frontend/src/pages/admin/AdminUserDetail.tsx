import { useMemo, useState, type FormEvent, type ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { ArrowLeft, BadgeCheck, CalendarPlus, CheckCircle, ChevronDown, ChevronRight, Download, Dumbbell, KeyRound, Mail, MailCheck, MailX, Phone, Trash2, XCircle } from 'lucide-react'
import { adminApi } from '../../api/admin'
import { Avatar } from '../../components/ui/Avatar'
import { Button } from '../../components/ui/Button'
import { Modal } from '../../components/ui/Modal'
import { ConfirmDialog } from '../../components/ui/ConfirmDialog'
import { LoadingSpinner } from '../../components/ui/LoadingSpinner'
import { TrainingHistoryPanel } from './TrainingHistoryPanel'
import { useToast } from '../../context/ToastContext'
import type { EventCategory, EventInstance, UserEnrollment } from '../../types'
import clsx from 'clsx'
import { inputClassLg, textareaClassLg } from '../../utils/fieldClass'
import { todayIso } from '../../utils/calendarRange'
import { invalidateEnrollmentChange } from '../../utils/enrollmentInvalidation'

const categoryLabelKey: Record<EventCategory, string> = {
  TRAINING: 'archive.categoryTraining',
  CAMP: 'archive.categoryCamp',
  COURSE: 'archive.categoryCourse',
}

const ARCHIVE_PAGE_SIZE = 50

function formatSchedule(en: UserEnrollment): string {
  const datePart = en.endDate && en.endDate !== en.startDate
    ? `${en.startDate} – ${en.endDate}`
    : en.startDate
  const timePart = en.startTime ? ` · ${en.startTime}${en.endTime ? `–${en.endTime}` : ''}` : ''
  return datePart + timePart
}

function isUpcoming(event: EventInstance): boolean {
  const today = todayIso()
  return (event.endDate ?? event.startDate) >= today
}

export function AdminUserDetail({ userId, onBack }: { userId: string; onBack: () => void }) {
  const { t } = useTranslation('admin')
  const { showToast } = useToast()
  const queryClient = useQueryClient()

  const [toDelete, setToDelete] = useState<UserEnrollment | null>(null)
  const [addOpen, setAddOpen] = useState(false)
  const [selectedEventId, setSelectedEventId] = useState('')
  const [note, setNote] = useState('')
  const [archiveExpanded, setArchiveExpanded] = useState(false)
  const [archivePage, setArchivePage] = useState(1)
  const [confirmUnflagAthlete, setConfirmUnflagAthlete] = useState(false)
  const [confirmErasePlan, setConfirmErasePlan] = useState(false)
  // Events and trainings are two separate worlds the admin comes here for one at a time — a segmented switch keeps
  // each self-contained instead of stacking mixed, half-collapsible blocks.
  const [section, setSection] = useState<'events' | 'trainings'>('events')

  const userQuery = useQuery({
    queryKey: ['admin-user', userId],
    queryFn: () => adminApi.getUser(userId),
  })

  // The client's training history — fetched up front so the switch shows a count and flips instantly. This makes
  // the "Users" tab the one place to reach ANY client's trainings, even someone not currently enrolled anywhere.
  const trainingHistoryQuery = useQuery({
    queryKey: ['admin', 'training-user-history', userId],
    queryFn: () => adminApi.getTrainingUserHistory(userId),
  })

  const trainingsQuery = useQuery({ queryKey: ['admin', 'events', 'TRAINING'], queryFn: () => adminApi.getEvents('TRAINING'), enabled: addOpen })
  const campsQuery = useQuery({ queryKey: ['admin', 'events', 'CAMP'], queryFn: () => adminApi.getEvents('CAMP'), enabled: addOpen })
  const coursesQuery = useQuery({ queryKey: ['admin', 'events', 'COURSE'], queryFn: () => adminApi.getEvents('COURSE'), enabled: addOpen })

  const eventOptions = useMemo(() => {
    const tag = (events: EventInstance[] | undefined, cat: EventCategory) =>
      (events ?? []).filter(e => e.active && isUpcoming(e)).map(e => ({ ...e, category: cat }))
    return [
      ...tag(trainingsQuery.data, 'TRAINING'),
      ...tag(campsQuery.data, 'CAMP'),
      ...tag(coursesQuery.data, 'COURSE'),
    ].sort((a, b) => a.startDate.localeCompare(b.startDate))
  }, [trainingsQuery.data, campsQuery.data, coursesQuery.data])

  const invalidate = () => queryClient.invalidateQueries({ queryKey: ['admin-user', userId] })

  const deleteMutation = useMutation({
    mutationFn: ({ id, notify }: { id: string; notify: boolean }) => adminApi.deleteEnrollment(id, notify),
    onSuccess: () => {
      showToast(t('users.detail.removeEnrollmentSuccess'))
      setToDelete(null)
      invalidateEnrollmentChange(queryClient, { userId })
    },
    onError: (e: Error) => showToast(e.message, 'error'),
  })

  const addMutation = useMutation({
    mutationFn: () =>
      adminApi.adminEnroll({
        eventId: selectedEventId,
        userId,
        note: note.trim() || undefined,
      }),
    onSuccess: () => {
      showToast(t('users.detail.addEnrollmentSuccess'))
      setAddOpen(false)
      // Refresh by the event that was picked, not just the card: the event lists and counts change too.
      invalidateEnrollmentChange(queryClient, { eventId: selectedEventId, userId })
      setSelectedEventId('')
      setNote('')
    },
    onError: (e: Error) => showToast(e.message, 'error'),
  })

  const exportMutation = useMutation({
    mutationFn: () => adminApi.exportUserData(userId),
    onSuccess: (blob) => {
      const url = URL.createObjectURL(blob)
      const link = document.createElement('a')
      link.href = url
      link.download = `dane-${userQuery.data?.lastName ?? 'uzytkownik'}-${todayIso()}.zip`
      document.body.appendChild(link)
      link.click()
      link.remove()
      // Revoking right after click() cancels the download in some browsers; give it a moment.
      setTimeout(() => URL.revokeObjectURL(url), 1000)
    },
    onError: (e: Error) => showToast(e.message, 'error'),
  })

  const eraseP1Mutation = useMutation({
    mutationFn: () => adminApi.eraseTrainingPlan(userId),
    onSuccess: (erased) => {
      // The counts, not just a "done": this is the one irreversible action on the page, and a dialog
      // that simply closes leaves the admin guessing whether it ran at all. `notes` covers both the
      // ones on their trainings and the ones on their group sessions — and only ever the caller's own.
      showToast(t('users.detail.erasePlanDone', erased))
      setConfirmErasePlan(false)
      // invalidate(), not a hand-written key: this panel is registered as ['admin-user', userId],
      // so ['admin', 'user', userId] matched no query at all and the one irreversible action on the
      // page refreshed nothing. Harmless today only because the payload carries nothing the erasure
      // changes — the first field that does would fail silently.
      invalidate()
      queryClient.invalidateQueries({ queryKey: ['admin', 'athletes'] })
      // The notebook loses rows about this person, so every note query and marker is now stale.
      queryClient.invalidateQueries({ queryKey: ['admin', 'notes'] })
    },
    onError: (e: Error) => showToast(e.message, 'error'),
  })

  // Flagging is non-destructive both ways: clearing it only hides the calendar, the plan and its
  // history stay in the database. The confirm below says so, so nobody hesitates over the switch.
  const athleteMutation = useMutation({
    mutationFn: (enabled: boolean) => adminApi.setAthlete(userId, enabled),
    onSuccess: (_data, enabled) => {
      showToast(t(enabled ? 'users.detail.athleteEnabled' : 'users.detail.athleteDisabled'))
      setConfirmUnflagAthlete(false)
      invalidate()
      queryClient.invalidateQueries({ queryKey: ['admin', 'athletes'] })
      queryClient.invalidateQueries({ queryKey: ['admin-users'] })
    },
    onError: (e: Error) => showToast(e.message, 'error'),
  })

  if (userQuery.isLoading) return <LoadingSpinner />
  if (userQuery.isError || !userQuery.data) {
    return (
      <div>
        <BackButton onBack={onBack} label={t('users.detail.back')} />
        <p className="text-red-400 text-sm mt-4">{t('users.detail.loadError')}</p>
      </div>
    )
  }

  const user = userQuery.data

  const openAdd = () => {
    setNote('')
    setSelectedEventId('')
    setAddOpen(true)
  }

  const renderEnrollment = (en: UserEnrollment) => (
    <div key={en.id} className="flex items-start justify-between gap-3 bg-surface-800/50 border border-surface-800 rounded-lg px-4 py-3">
      <div className="min-w-0">
        <div className="flex items-center gap-2">
          <span className="px-2 py-0.5 text-xs rounded-full bg-primary-500/15 text-primary-300">
            {t(categoryLabelKey[en.category])}
          </span>
          <p className="font-medium text-surface-100 truncate">{en.eventName}</p>
          {en.addedByAdmin && (
            <span className="px-1.5 py-0.5 text-xs bg-surface-800 text-surface-400 rounded">admin</span>
          )}
        </div>
        <p className="text-sm text-surface-400 mt-0.5">{formatSchedule(en)}{en.location ? ` · ${en.location}` : ''}</p>
        {en.note && <p className="text-sm text-surface-500 mt-1 whitespace-pre-wrap">{en.note}</p>}
      </div>
      <Button
        variant="danger"
        size="sm"
        aria-label={en.past ? t('users.detail.removeArchiveTitle') : t('users.detail.removeEnrollmentTitle')}
        onClick={() => setToDelete(en)}
      >
        <Trash2 className="w-4 h-4" />
      </Button>
    </div>
  )

  return (
    <div>
      <BackButton onBack={onBack} label={t('users.detail.back')} />

      {/* Profile header */}
      <div className="flex items-center gap-4 mt-4 mb-6">
        <Avatar src={user.avatarUrl} name={`${user.firstName} ${user.lastName}`} className="w-16 h-16" textClassName="text-xl" />
        <div>
          <h2 className="text-xl font-semibold text-surface-100">{user.firstName} {user.lastName}</h2>
          <p className="text-surface-400 text-sm flex items-center gap-1"><Mail className="w-4 h-4" /> {user.email}</p>
          {user.role === 'ADMIN' && (
            <span className="inline-flex items-center gap-1 mt-1 text-xs px-2 py-1 rounded-full bg-primary-500/15 text-primary-300">
              <BadgeCheck className="w-3.5 h-3.5" />
              {user.superAdmin ? t('users.superAdmin') : t('users.admin')}
            </span>
          )}
        </div>
      </div>

      {/* Profile details (read-only) */}
      <div className="bg-surface-900 border border-surface-800 rounded-xl p-6 mb-8 grid grid-cols-1 sm:grid-cols-2 gap-4 text-sm">
        <ProfileRow icon={<Phone className="w-4 h-4" />} label={t('users.phone')} value={user.phone ?? '—'} />
        <ProfileRow
          icon={user.emailVerified ? <CheckCircle className="w-4 h-4 text-green-400" /> : <XCircle className="w-4 h-4 text-amber-400" />}
          label={t('users.detail.emailVerified')}
          value={user.emailVerified ? t('users.detail.yes') : t('users.detail.no')}
        />
        <ProfileRow
          icon={user.marketingConsent ? <MailCheck className="w-4 h-4 text-emerald-400" /> : <MailX className="w-4 h-4 text-surface-500" />}
          label={t('users.detail.marketing')}
          value={user.marketingConsent ? t('users.detail.yes') : t('users.detail.no')}
        />
        <ProfileRow icon={<KeyRound className="w-4 h-4" />} label={t('users.detail.accountType')} value={user.oauthLinked ? 'Google' : (user.hasPassword ? t('users.detail.password') : '—')} />
        <ProfileRow label={t('users.created')} value={new Date(user.createdAt).toLocaleDateString('pl-PL')} />
      </div>

      {/* GDPR access request: one ZIP with everything held about the person, ready to send them. */}
      <div className="bg-surface-900 border border-surface-800 rounded-xl p-6 mb-8 flex flex-col sm:flex-row sm:items-center justify-between gap-4">
        <div className="flex items-start gap-3">
          <Download className="w-5 h-5 mt-0.5 shrink-0 text-surface-500" />
          <div>
            <p className="font-medium text-surface-100">{t('users.detail.exportTitle')}</p>
            <p className="text-sm text-surface-400 mt-0.5">{t('users.detail.exportDesc')}</p>
          </div>
        </div>
        <Button variant="ghost" size="sm" loading={exportMutation.isPending}
          onClick={() => exportMutation.mutate()}>
          {t('users.detail.exportAction')}
        </Button>
      </div>

      {/* 1-on-1 coaching. Separate from the admin role: it grants no rights, it unlocks a calendar. */}
      <div className="bg-surface-900 border border-surface-800 rounded-xl p-6 mb-8 flex flex-col sm:flex-row sm:items-center justify-between gap-4">
        <div className="flex items-start gap-3">
          <Dumbbell className={clsx('w-5 h-5 mt-0.5 shrink-0', user.isAthlete ? 'text-primary-400' : 'text-surface-500')} />
          <div>
            <p className="font-medium text-surface-100">{t('users.detail.athleteTitle')}</p>
            <p className="text-sm text-surface-400 mt-0.5">
              {user.isAthlete ? t('users.detail.athleteOnDesc') : t('users.detail.athleteOffDesc')}
            </p>
          </div>
        </div>
        <Button
          variant={user.isAthlete ? 'ghost' : 'primary'}
          size="sm"
          loading={athleteMutation.isPending}
          onClick={() => (user.isAthlete ? setConfirmUnflagAthlete(true) : athleteMutation.mutate(true))}
        >
          {user.isAthlete ? t('users.detail.athleteDisable') : t('users.detail.athleteEnable')}
        </Button>
      </div>

      {/* Erasing the plan is a different act from hiding it, so it gets a different button and a
          different colour. Shown regardless of the athlete flag: an account that already lost the
          flag is precisely the one whose plan data has no other route out of the panel. */}
      <div className="bg-surface-900 border border-surface-800 rounded-xl p-6 mb-8 flex flex-col sm:flex-row sm:items-center justify-between gap-4">
        <div className="flex items-start gap-3">
          <Trash2 className="w-5 h-5 mt-0.5 shrink-0 text-surface-500" />
          <div>
            <p className="font-medium text-surface-100">{t('users.detail.erasePlanTitle')}</p>
            <p className="text-sm text-surface-400 mt-0.5">{t('users.detail.erasePlanDesc')}</p>
          </div>
        </div>
        <Button variant="danger" size="sm" loading={eraseP1Mutation.isPending}
          onClick={() => setConfirmErasePlan(true)}>
          {t('users.detail.erasePlanAction')}
        </Button>
      </div>

      {/* Section switch: events vs trainings — the admin comes here for one or the other. */}
      {(() => {
        const eventsCount = user.currentEnrollments.length
        const trainingsCount = trainingHistoryQuery.data?.subscriptions.filter(s => s.active).length
        const tabClass = (active: boolean) => clsx(
          'flex-1 sm:flex-none px-4 py-2 text-sm font-medium rounded-lg transition-colors',
          active ? 'bg-surface-800 text-primary-400 border border-primary-500/40' : 'text-surface-400 hover:text-surface-200 hover:bg-surface-800/50',
        )
        return (
          <div className="flex gap-2 mb-6">
            <button type="button" onClick={() => setSection('events')} className={tabClass(section === 'events')}>
              {t('users.detail.tabEvents')} <span className="text-surface-500">({eventsCount})</span>
            </button>
            <button type="button" onClick={() => setSection('trainings')} className={tabClass(section === 'trainings')}>
              {t('users.detail.tabTrainings')}{trainingsCount != null && <span className="text-surface-500"> ({trainingsCount})</span>}
            </button>
          </div>
        )
      })()}

      {section === 'events' ? (
        <>
          {/* Current enrollments */}
          <div className="flex items-center justify-between mb-3">
            <h3 className="text-lg font-semibold text-surface-100">{t('users.detail.currentTitle')}</h3>
            <Button variant="primary" size="sm" onClick={openAdd}>
              <CalendarPlus className="w-4 h-4 mr-2" />
              {t('users.detail.addToEvent')}
            </Button>
          </div>
          <div className="space-y-2 mb-8">
            {user.currentEnrollments.length === 0
              ? <p className="text-surface-500 text-sm">{t('users.detail.noCurrent')}</p>
              : user.currentEnrollments.map(renderEnrollment)}
          </div>

          {/* Archive — collapsible, paginated 50/page */}
          {(() => {
            const archiveTotal = user.pastEnrollments.length
            const totalPages = Math.max(1, Math.ceil(archiveTotal / ARCHIVE_PAGE_SIZE))
            const pageSafe = Math.min(Math.max(1, archivePage), totalPages)
            const slice = user.pastEnrollments.slice(
              (pageSafe - 1) * ARCHIVE_PAGE_SIZE,
              pageSafe * ARCHIVE_PAGE_SIZE,
            )
            return (
              <>
                <button
                  type="button"
                  onClick={() => setArchiveExpanded(v => !v)}
                  aria-expanded={archiveExpanded}
                  className="flex items-center gap-2 text-lg font-semibold text-surface-100 hover:text-primary-300 transition-colors mb-3"
                >
                  {archiveExpanded ? <ChevronDown className="w-5 h-5" /> : <ChevronRight className="w-5 h-5" />}
                  {t('users.detail.archiveTitle')}
                  <span className="text-sm text-surface-500 font-normal">({archiveTotal})</span>
                </button>
                {archiveExpanded && (
                  archiveTotal === 0 ? (
                    <p className="text-surface-500 text-sm">{t('users.detail.noArchive')}</p>
                  ) : (
                    <>
                      <div className="space-y-2">{slice.map(renderEnrollment)}</div>
                      {totalPages > 1 && (
                        <div className="flex items-center justify-between mt-4">
                          <span className="text-sm text-surface-500">
                            {t('users.pageOf', { page: pageSafe, total: totalPages })}
                          </span>
                          <div className="flex gap-2">
                            <Button variant="ghost" size="sm" disabled={pageSafe === 1} onClick={() => setArchivePage(p => p - 1)}>
                              {t('users.prevPage')}
                            </Button>
                            <Button variant="ghost" size="sm" disabled={pageSafe === totalPages} onClick={() => setArchivePage(p => p + 1)}>
                              {t('users.nextPage')}
                            </Button>
                          </div>
                        </div>
                      )}
                    </>
                  )
                )}
              </>
            )
          })()}
        </>
      ) : (
        trainingHistoryQuery.isLoading || !trainingHistoryQuery.data
          ? <LoadingSpinner />
          : <TrainingHistoryPanel key={userId} history={trainingHistoryQuery.data} />
      )}

      {/* Add-to-event modal */}
      <Modal isOpen={addOpen} onClose={() => setAddOpen(false)} title={t('users.detail.addToEvent')}>
        <form onSubmit={(e: FormEvent) => { e.preventDefault(); addMutation.mutate() }} className="space-y-4">
          <div>
            <label htmlFor="user-detail-event" className="block text-sm text-surface-300 mb-1">{t('users.detail.event')}</label>
            <select
              id="user-detail-event"
              value={selectedEventId}
              required
              onChange={e => setSelectedEventId(e.target.value)}
              className={inputClassLg}
            >
              <option value="">{t('users.detail.selectEvent')}</option>
              {eventOptions.map(ev => (
                <option key={ev.id} value={ev.id}>
                  {t(categoryLabelKey[ev.category])} · {ev.eventTypeName} — {ev.startDate}
                </option>
              ))}
            </select>
            {addOpen && eventOptions.length === 0 && !trainingsQuery.isFetching && (
              <p className="text-xs text-surface-500 mt-1">{t('users.detail.noUpcomingEvents')}</p>
            )}
          </div>
          <div>
            <label htmlFor="user-detail-note" className="block text-sm text-surface-300 mb-1">{t('users.detail.note')}</label>
            <textarea
              id="user-detail-note"
              value={note}
              rows={3}
              onChange={e => setNote(e.target.value)}
              className={textareaClassLg}
            />
          </div>
          <div className="flex justify-end gap-3">
            <Button type="button" variant="ghost" size="sm" onClick={() => setAddOpen(false)}>{t('users.cancel')}</Button>
            <Button type="submit" variant="primary" size="sm" loading={addMutation.isPending} disabled={!selectedEventId}>
              {t('users.detail.addConfirm')}
            </Button>
          </div>
        </form>
      </Modal>

      {/* Delete enrollment confirm — notify only for upcoming (non-archive) */}
      <ConfirmDialog
        isOpen={toDelete !== null}
        onClose={() => setToDelete(null)}
        onConfirm={() => toDelete && deleteMutation.mutate({ id: toDelete.id, notify: !toDelete.past })}
        title={toDelete?.past ? t('users.detail.removeArchiveTitle') : t('users.detail.removeEnrollmentTitle')}
        message={toDelete
          ? (toDelete.past ? t('users.detail.removeArchiveMessage', { event: toDelete.eventName }) : t('users.detail.removeEnrollmentMessage', { event: toDelete.eventName }))
          : ''}
        confirmLabel={toDelete?.past ? t('users.detail.removeArchiveConfirm') : t('users.detail.removeEnrollmentConfirm')}
        danger
        loading={deleteMutation.isPending}
      />

      {/* Not marked danger: nothing is deleted, the calendar just stops being reachable. */}
      <ConfirmDialog
        isOpen={confirmUnflagAthlete}
        onClose={() => setConfirmUnflagAthlete(false)}
        onConfirm={() => athleteMutation.mutate(false)}
        title={t('users.detail.athleteDisableTitle')}
        message={t('users.detail.athleteDisableMessage', { name: `${user.firstName} ${user.lastName}` })}
        confirmLabel={t('users.detail.athleteDisable')}
        loading={athleteMutation.isPending}
      />

      <ConfirmDialog
        isOpen={confirmErasePlan}
        onClose={() => setConfirmErasePlan(false)}
        onConfirm={() => eraseP1Mutation.mutate()}
        title={t('users.detail.erasePlanTitle')}
        message={t('users.detail.erasePlanMessage', { name: `${user.firstName} ${user.lastName}` })}
        confirmLabel={t('users.detail.erasePlanAction')}
        danger
        loading={eraseP1Mutation.isPending}
      />
    </div>
  )
}

function BackButton({ onBack, label }: { onBack: () => void; label: string }) {
  return (
    <button onClick={onBack} className="inline-flex items-center gap-1 text-sm text-surface-400 hover:text-surface-200">
      <ArrowLeft className="w-4 h-4" /> {label}
    </button>
  )
}

function ProfileRow({ icon, label, value }: { icon?: ReactNode; label: string; value: string }) {
  return (
    <div className="flex items-center gap-2">
      {icon && <span className="text-surface-500">{icon}</span>}
      <span className="text-surface-400">{label}:</span>
      <span className="text-surface-100">{value}</span>
    </div>
  )
}
