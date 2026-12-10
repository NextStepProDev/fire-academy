import { useState, Fragment } from 'react'
import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query'
import { useTranslation } from 'react-i18next'
import { adminApi } from '../../api/admin'
import { Button } from '../../components/ui/Button'
import { Modal } from '../../components/ui/Modal'
import { AdminPrivateNote } from '../../components/notes/AdminPrivateNote'
import { useNoteMarkers } from '../../components/notes/useNoteMarkers'
import { ConfirmDialog } from '../../components/ui/ConfirmDialog'
import { LoadingSpinner } from '../../components/ui/LoadingSpinner'
import { useToast } from '../../context/ToastContext'
import { CheckCircle, ChevronDown, ChevronRight, Mail, MessageSquare, NotebookPen, Pencil, Trash2, UserPlus } from 'lucide-react'
import type { EventCategory, EventInstance } from '../../types'
import clsx from 'clsx'
import { inputClass, textareaClass, textareaClassFixed } from '../../utils/fieldClass'
import { todayIso } from '../../utils/calendarRange'
import { hhmm } from '../../utils/dates'
import { SHORT_STALE_MS } from '../../utils/queryFreshness'
import { DateInput } from '../../components/ui/DateInput'
import { OptionalTimeField } from '../../components/ui/OptionalTimeField'
import { defaultEndFor, timeToMinutes } from '../../utils/timeOfDay'
import { invalidateEnrollmentChange } from '../../utils/enrollmentInvalidation'

interface AdminEventsProps {
  category: EventCategory
}

function EventCard({
  event,
  hasNote,
  onEdit,
  onDelete,
  onToggleActive,
}: {
  event: EventInstance
  hasNote: boolean
  onEdit: (ev: EventInstance) => void
  onDelete: (ev: EventInstance) => void
  onToggleActive: (id: string) => void
}) {
  const { t } = useTranslation('admin')
  const { t: tc } = useTranslation('calendar')
  const { showToast } = useToast()
  const queryClient = useQueryClient()
  const [expanded, setExpanded] = useState(false)
  const [expandedNote, setExpandedNote] = useState<string | null>(null)
  const [isAdding, setIsAdding] = useState(false)
  const [enrollDeleteId, setEnrollDeleteId] = useState<string | null>(null)
  const [userSearch, setUserSearch] = useState('')
  const [selectedUserId, setSelectedUserId] = useState('')
  const [note, setNote] = useState('')
  const [isSendingEmail, setIsSendingEmail] = useState(false)
  const [emailMessage, setEmailMessage] = useState('')
  const [emailConfirm, setEmailConfirm] = useState(false)
  const [emailSuccess, setEmailSuccess] = useState<number | null>(null)

  // One query per event row, so this single line is as many requests as the list is long. That is
  // why it may not be staleTime 0: fifteen terms on screen meant fifteen requests on every window
  // focus, against a bucket the backend rations at 60/min — the burst that walked the panel into
  // the rate limiter. The count below is a headline number; half a minute behind is invisible, and
  // the mutations on this row invalidate the key anyway.
  const { data: enrollments } = useQuery({
    queryKey: ['admin', 'enrollments', event.id],
    queryFn: () => adminApi.getEnrollmentsByEvent(event.id),
    staleTime: SHORT_STALE_MS,
  })

  const enrollCount = enrollments?.length ?? 0

  // Enrollment = an existing account. The admin searches for a user and picks them from the list.
  const usersQuery = useQuery({
    queryKey: ['admin', 'users', 'enroll-search', userSearch],
    queryFn: () => adminApi.getUsers({ search: userSearch.trim() || undefined, size: 10 }),
    enabled: isAdding,
    staleTime: 30_000,
  })

  // Shown next to Save. The two refusals that actually happen here — the event is full, the person is
  // already on the list — are things the admin has to read and act on, so they belong in the form, not
  // in a toast that slides away.
  const [addError, setAddError] = useState<string | null>(null)

  const addMut = useMutation({
    mutationFn: () => adminApi.adminEnroll({
      eventId: event.id,
      userId: selectedUserId,
      note: note.trim() || undefined,
    }),
    onMutate: () => setAddError(null),
    onError: (e: Error) => setAddError(e.message),
    onSuccess: () => {
      invalidateEnrollmentChange(queryClient, { eventId: event.id, userId: selectedUserId })
      setIsAdding(false)
    },
  })

  const deleteMut = useMutation({
    mutationFn: (id: string) => adminApi.deleteEnrollment(id),
    // The removed person is known only by the enrollment id here, so every user card is refreshed.
    onSuccess: () => invalidateEnrollmentChange(queryClient, { eventId: event.id }),
    onError: (e: Error) => showToast(e.message, 'error'),
  })

  const bulkEmailMut = useMutation({
    mutationFn: () => adminApi.sendBulkEmail({ eventId: event.id, message: emailMessage }),
    // The one failure in this file that must never pass silently: a send that did not happen looks
    // exactly like one that did, and the admin walks away believing every participant was told.
    onError: (e: Error) => showToast(e.message, 'error'),
    onSuccess: (data) => {
      setEmailConfirm(false)
      setIsSendingEmail(false)
      setEmailMessage('')
      setEmailSuccess(data.recipientCount)
      setTimeout(() => setEmailSuccess(null), 4000)
    },
  })

  // Number of real recipients = unique emails excluding anonymized accounts (those are skipped by the backend).
  // Must match the server-side send filter (isAnonymized → email ends with @usuniety.rodo).
  const uniqueEmails = enrollments
    ? new Set(
        enrollments
          .filter(e => !e.email.toLowerCase().endsWith('@usuniety.rodo'))
          .map(e => e.email.toLowerCase()),
      ).size
    : 0

  const openAdd = () => {
    setUserSearch('')
    setSelectedUserId('')
    setNote('')
    setIsAdding(true)
  }

  return (
    <div className={clsx('bg-surface-900 border border-surface-800 rounded-xl overflow-hidden', !event.active && 'opacity-50')}>
      <div className="px-4 py-4 flex items-start gap-4 cursor-pointer hover:bg-surface-800/30 transition-colors" onClick={() => setExpanded(!expanded)}>
        <div className="mt-0.5 p-0.5 text-surface-400 shrink-0">
          {expanded ? <ChevronDown className="w-4 h-4" /> : <ChevronRight className="w-4 h-4" />}
        </div>

        <div className="flex-1 min-w-0">
          <p className="flex items-center gap-1.5 font-medium text-surface-100">
            {hasNote && (
              <NotebookPen aria-label={tc('notes.marker')} className="h-3.5 w-3.5 shrink-0 text-amber-400" />
            )}
            {event.eventTypeName}
          </p>
          <p className="text-sm text-surface-400">
            {event.startDate}{event.endDate ? ` – ${event.endDate}` : ''}
            {event.startTime ? ` · ${hhmm(event.startTime)}${event.endTime ? ` – ${hhmm(event.endTime)}` : ''}` : ''}
            {event.location ? ` · ${event.location}` : ''}
          </p>
          <p className="text-sm text-surface-500">
            {event.price != null && `${event.price} PLN · `}
            {t('events.enrolled')}: {enrollCount}
            {event.maxParticipants != null && ` / ${event.maxParticipants}`}
          </p>
        </div>

        <div className="flex items-center gap-1 shrink-0" onClick={e => e.stopPropagation()}>
          <button onClick={() => onToggleActive(event.id)} className={clsx('px-2 py-1 text-xs rounded', event.active ? 'bg-green-900/30 text-green-400' : 'bg-surface-800 text-surface-500')}>
            {event.active ? t('actions.deactivate') : t('actions.activate')}
          </button>
          <button onClick={() => onEdit(event)} aria-label={t('actions.edit')} title={t('actions.edit')} className="p-1 text-surface-400 hover:text-primary-400"><Pencil className="w-4 h-4" /></button>
          <button onClick={() => onDelete(event)} className="p-1 text-surface-400 hover:text-rose-400"><Trash2 className="w-4 h-4" /></button>
        </div>
      </div>

      {expanded && (
        <div className="border-t border-surface-800 px-5 py-3">
          <div className="flex justify-end gap-2 mb-3">
            {emailSuccess !== null && (
              <span className="flex items-center gap-1.5 text-sm text-green-400 mr-auto">
                <CheckCircle className="w-4 h-4" />
                {t('bulkEmail.success', { count: emailSuccess })}
              </span>
            )}
            {enrollCount > 0 && (
              <Button variant="ghost" size="sm" onClick={() => { setEmailMessage(''); setIsSendingEmail(true) }}>
                <Mail className="w-4 h-4 mr-1.5" />
                {t('actions.sendMessage')}
              </Button>
            )}
            <Button variant="primary" size="sm" onClick={openAdd}>
              <UserPlus className="w-4 h-4 mr-1.5" />
              {t('actions.addEnrollment')}
            </Button>
          </div>
          {!enrollCount ? (
            <p className="text-sm text-surface-500 py-2">{t('enrollments.noItems')}</p>
          ) : (
            <div className="overflow-x-auto">
              <table className="w-full text-sm">
                <thead>
                  <tr className="border-b border-surface-800 text-left text-surface-400">
                    <th className="pb-2 pr-4">{t('enrollments.firstName')}</th>
                    <th className="pb-2 pr-4">{t('enrollments.lastName')}</th>
                    <th className="pb-2 pr-4">{t('enrollments.email')}</th>
                    <th className="pb-2 pr-4">{t('enrollments.phone')}</th>
                    <th className="pb-2 pr-4">{t('enrollments.date')}</th>
                    <th className="pb-2"></th>
                  </tr>
                </thead>
                <tbody>
                  {enrollments!.map(en => (
                    <Fragment key={en.id}>
                      <tr className="border-b border-surface-800/50">
                        <td className="py-2.5 pr-4 text-surface-100">{en.firstName}</td>
                        <td className="py-2.5 pr-4 text-surface-100">{en.lastName}</td>
                        <td className="py-2.5 pr-4 text-surface-300">{en.email}</td>
                        <td className="py-2.5 pr-4 text-surface-300">{en.phone ?? '—'}</td>
                        <td className="py-2.5 pr-4 text-surface-500">
                          {new Date(en.createdAt).toLocaleDateString('pl')}
                          {en.addedByAdmin && <span className="ml-2 px-1.5 py-0.5 text-xs bg-surface-800 text-surface-400 rounded">admin</span>}
                        </td>
                        <td className="py-2.5">
                          <div className="flex items-center justify-end gap-1">
                            <span className="w-6 flex justify-center">
                              {en.note && (
                                <button
                                  onClick={() => setExpandedNote(expandedNote === en.id ? null : en.id)}
                                  className={`p-1 ${expandedNote === en.id ? 'text-primary-400' : 'text-surface-400 hover:text-primary-400'}`}
                                  title={t('enrollments.note')}
                                >
                                  <MessageSquare className="w-4 h-4" />
                                </button>
                              )}
                            </span>
                            <button onClick={() => setEnrollDeleteId(en.id)} className="p-1 text-surface-400 hover:text-rose-400">
                              <Trash2 className="w-4 h-4" />
                            </button>
                          </div>
                        </td>
                      </tr>
                      {expandedNote === en.id && en.note && (
                        <tr className="border-b border-surface-800/50">
                          <td colSpan={6} className="pb-3 pt-1 px-1">
                            <div className="bg-surface-800 rounded-lg p-3 text-sm text-surface-300 whitespace-pre-wrap">
                              {en.note}
                            </div>
                          </td>
                        </tr>
                      )}
                    </Fragment>
                  ))}
                </tbody>
              </table>
            </div>
          )}

          {/* Never gated on "the term is over": past terms are the ones there is something to say about. */}
          <AdminPrivateNote anchor={{ target: 'event', id: event.id }} />
        </div>
      )}

      <Modal isOpen={isAdding} onClose={() => setIsAdding(false)} title={t('actions.addEnrollment')}>
        <div className="space-y-4">
          <div>
            <label htmlFor="event-select-user" className="block text-sm font-medium text-surface-300 mb-1">{t('enrollments.selectUser')}</label>
            <input
              id="event-select-user"
              value={userSearch}
              onChange={e => setUserSearch(e.target.value)}
              placeholder={t('enrollments.searchUserPlaceholder')}
              className={inputClass}
            />
            <div className="mt-2 max-h-56 overflow-y-auto rounded-lg border border-surface-800 divide-y divide-surface-800">
              {usersQuery.isLoading ? (
                <p className="px-3 py-3 text-sm text-surface-500">…</p>
              ) : usersQuery.data?.content.length ? (
                usersQuery.data.content.map(u => (
                  <button
                    key={u.id}
                    type="button"
                    onClick={() => setSelectedUserId(u.id)}
                    className={clsx(
                      'w-full text-left px-3 py-2.5 transition-colors',
                      selectedUserId === u.id ? 'bg-primary-500/15 text-surface-100' : 'text-surface-300 hover:bg-surface-800'
                    )}
                  >
                    <span className="block text-sm font-medium">{u.firstName} {u.lastName}</span>
                    <span className="block text-xs text-surface-500">{u.email}{u.phone ? ` · ${u.phone}` : ''}</span>
                  </button>
                ))
              ) : (
                <p className="px-3 py-3 text-sm text-surface-500">{t('enrollments.noUsers')}</p>
              )}
            </div>
          </div>
          <div>
            <label htmlFor="event-note" className="block text-sm font-medium text-surface-300 mb-1">
              {t('enrollments.note')} <span className="text-surface-500 font-normal">({t('enrollments.optional')})</span>
            </label>
            <textarea id="event-note" value={note} onChange={e => setNote(e.target.value)} rows={3} maxLength={2000} className={textareaClassFixed} />
          </div>
          {addError && (
            <p role="alert" className="rounded-lg bg-rose-500/10 px-3 py-2 text-sm text-rose-300">{addError}</p>
          )}
          <div className="flex justify-end gap-3">
            <Button variant="ghost" size="sm" onClick={() => setIsAdding(false)}>{t('actions.cancel')}</Button>
            <Button variant="primary" size="sm" onClick={() => addMut.mutate()} loading={addMut.isPending} disabled={!selectedUserId}>{t('actions.save')}</Button>
          </div>
        </div>
      </Modal>

      <ConfirmDialog
        isOpen={!!enrollDeleteId}
        onClose={() => setEnrollDeleteId(null)}
        onConfirm={() => { if (enrollDeleteId) { deleteMut.mutate(enrollDeleteId); setEnrollDeleteId(null) } }}
        title={t('confirm.deleteTitle')}
        message={t('confirm.delete')}
        confirmLabel={t('actions.delete')}
        danger
      />

      <Modal isOpen={isSendingEmail} onClose={() => setIsSendingEmail(false)} title={t('bulkEmail.title')}>
        <div className="space-y-4">
          <p className="text-sm text-surface-400">
            {event.eventTypeName} · {event.startDate}{event.location ? ` · ${event.location}` : ''}
          </p>
          <div>
            <textarea
              value={emailMessage}
              onChange={e => setEmailMessage(e.target.value)}
              rows={6}
              maxLength={5000}
              placeholder={t('bulkEmail.messagePlaceholder')}
              className={textareaClassFixed}
            />
            <p className="text-xs text-surface-500 mt-1 text-right">{emailMessage.length} / 5000</p>
          </div>
          <div className="flex justify-end gap-3">
            <Button variant="ghost" size="sm" onClick={() => setIsSendingEmail(false)}>{t('actions.cancel')}</Button>
            <Button
              variant="primary"
              size="sm"
              onClick={() => setEmailConfirm(true)}
              disabled={!emailMessage.trim()}
            >
              <Mail className="w-4 h-4 mr-1.5" />
              {t('bulkEmail.send')}
            </Button>
          </div>
        </div>
      </Modal>

      <ConfirmDialog
        isOpen={emailConfirm}
        onClose={() => setEmailConfirm(false)}
        onConfirm={() => bulkEmailMut.mutate()}
        title={t('bulkEmail.confirmTitle')}
        message={t('bulkEmail.confirmMessage', { count: uniqueEmails, event: event.eventTypeName })}
        confirmLabel={t('bulkEmail.send')}
        loading={bulkEmailMut.isPending}
      />
    </div>
  )
}

export function AdminEvents({ category }: AdminEventsProps) {
  const { t } = useTranslation('admin')
  const { notedEventIds } = useNoteMarkers()
  const { showToast } = useToast()
  const queryClient = useQueryClient()
  const [editItem, setEditItem] = useState<EventInstance | null>(null)
  const [isCreating, setIsCreating] = useState(false)
  const [deleteTarget, setDeleteTarget] = useState<EventInstance | null>(null)
  const [form, setForm] = useState({ eventTypeName: '', description: '', startDate: '', endDate: '', startTime: '', endTime: '', location: '', price: '', maxParticipants: '' })
  // Rendered next to Save. A refused write that says nothing is indistinguishable from a dead button,
  // and the values in the form are the only copy the user has.
  const [saveError, setSaveError] = useState<string | null>(null)

  const queryKey = ['admin', 'events', category]
  // Opt out of the global keepPreviousData: switching category tabs is a different dataset,
  // so we'd rather show a spinner than briefly flash the other category's events/types.
  const { data: allEvents, isLoading } = useQuery({ queryKey, queryFn: () => adminApi.getEvents(category), staleTime: SHORT_STALE_MS, placeholderData: undefined })
  const { data: eventTypes } = useQuery({ queryKey: ['admin', 'event-types', category], queryFn: () => adminApi.getEventTypes(category), staleTime: SHORT_STALE_MS, placeholderData: undefined })

  const today = todayIso()
  const events = allEvents?.filter(ev => (ev.endDate ?? ev.startDate) >= today)

  const invalidate = () => {
    queryClient.invalidateQueries({ queryKey })
    queryClient.invalidateQueries({ queryKey: ['admin', 'event-types', category] })
    queryClient.invalidateQueries({ queryKey: ['public', 'events', category] })
    queryClient.invalidateQueries({ queryKey: ['public', 'event-types', category] })
  }

  const createMut = useMutation({
    mutationFn: () => {
      const matchedType = eventTypes?.find(et => et.name === form.eventTypeName)
      return adminApi.createEvent({
        eventTypeId: matchedType?.id,
        customName: matchedType ? undefined : form.eventTypeName,
        description: form.description || undefined,
        category,
        startDate: form.startDate,
        endDate: form.endDate || undefined,
        startTime: form.startTime || undefined,
        endTime: form.endTime || undefined,
        location: form.location || undefined,
        price: form.price ? Number(form.price) : undefined,
        maxParticipants: form.maxParticipants ? Number(form.maxParticipants) : undefined,
      })
    },
    onSuccess: invalidate,
  })
  const updateMut = useMutation({
    mutationFn: (id: string) => {
      const matchedType = eventTypes?.find(et => et.name === form.eventTypeName)
      return adminApi.updateEvent(id, {
        eventTypeId: matchedType?.id,
        customName: matchedType ? undefined : form.eventTypeName || undefined,
        description: form.description || undefined,
        startDate: form.startDate,
        endDate: form.endDate || undefined,
        startTime: form.startTime || undefined,
        endTime: form.endTime || undefined,
        location: form.location || undefined,
        price: form.price ? Number(form.price) : undefined,
        maxParticipants: form.maxParticipants ? Number(form.maxParticipants) : undefined,
      })
    },
    onSuccess: invalidate,
  })
  const deleteMut = useMutation({
    mutationFn: ({ id, force }: { id: string; force: boolean }) => adminApi.deleteEvent(id, force),
    onSuccess: invalidate,
    onError: (e: Error) => showToast(e.message, 'error'),
  })
  const toggleMut = useMutation({ mutationFn: adminApi.toggleEventActive, onSuccess: invalidate, onError: (e: Error) => showToast(e.message, 'error') })

  const openCreate = () => {
    setForm({ eventTypeName: '', description: '', startDate: '', endDate: '', startTime: '', endTime: '', location: '', price: '', maxParticipants: '' })
    setSaveError(null)
    setIsCreating(true)
  }
  const openEdit = (ev: EventInstance) => {
    setForm({
      eventTypeName: ev.eventTypeName,
      description: ev.description ?? '',
      startDate: ev.startDate,
      endDate: ev.endDate ?? '',
      startTime: ev.startTime ?? '',
      endTime: ev.endTime ?? '',
      location: ev.location ?? '',
      price: ev.price?.toString() ?? '',
      maxParticipants: ev.maxParticipants?.toString() ?? '',
    })
    setSaveError(null)
    setEditItem(ev)
  }

  const closeForm = () => { setIsCreating(false); setEditItem(null); setSaveError(null) }

  const handleSave = async () => {
    setSaveError(null)
    // Same rule as the server, only for a single day: a camp from the 20th 18:00 to the 27th 10:00
    // ends "earlier" in the day and is fine, but 18:00 to 10:00 on one day is a slip.
    const singleDay = !form.endDate || form.endDate === form.startDate
    if (singleDay && form.startTime && form.endTime
      && timeToMinutes(form.endTime) <= timeToMinutes(form.startTime)) {
      setSaveError(t('events.endAfterStart'))
      return
    }
    try {
      if (editItem) {
        await updateMut.mutateAsync(editItem.id)
        setEditItem(null)
      } else {
        await createMut.mutateAsync()
        setIsCreating(false)
      }
    } catch (e) {
      setSaveError(e instanceof Error ? e.message : String(e))
    }
  }

  // In edit mode, disable Save until something actually changes (compare against the loaded item,
  // using the same normalization openEdit applies when seeding the form).
  const isDirty = !editItem || (
    form.eventTypeName !== editItem.eventTypeName ||
    form.description !== (editItem.description ?? '') ||
    form.startDate !== editItem.startDate ||
    form.endDate !== (editItem.endDate ?? '') ||
    form.startTime !== (editItem.startTime ?? '') ||
    form.endTime !== (editItem.endTime ?? '') ||
    form.location !== (editItem.location ?? '') ||
    form.price !== (editItem.price?.toString() ?? '') ||
    form.maxParticipants !== (editItem.maxParticipants?.toString() ?? '')
  )

  if (isLoading) return <LoadingSpinner />

  return (
    <div>
      <div className="flex justify-between items-center mb-6">
        <h2 className="text-xl font-semibold text-surface-100">{t('events.title')}</h2>
        <Button variant="primary" size="sm" onClick={openCreate}>{t('actions.create')}</Button>
      </div>

      {!events?.length ? (
        <p className="text-surface-500">{t('events.noItems')}</p>
      ) : (
        <div className="space-y-3">
          {events.map(ev => (
            <EventCard
              key={ev.id}
              event={ev}
              hasNote={notedEventIds.has(ev.id)}
              onEdit={openEdit}
              onDelete={ev => setDeleteTarget(ev)}
              onToggleActive={id => toggleMut.mutate(id)}
            />
          ))}
        </div>
      )}

      <Modal
        isOpen={isCreating || !!editItem}
        onClose={closeForm}
        size="xl"
        title={editItem ? t('events.editTitle') : t('events.createTitle')}
      >
        <div className="space-y-4">
          <div>
            <label htmlFor="event-type-choice" className="block text-sm font-medium text-surface-300 mb-1">{t('events.eventType')}</label>
            <input
              id="event-type-choice"
              list={`event-types-${category}`}
              value={form.eventTypeName}
              onChange={e => setForm(f => ({ ...f, eventTypeName: e.target.value }))}
              placeholder={t('events.typeOrSelect')}
              className={inputClass}
            />
            <datalist id={`event-types-${category}`}>
              {eventTypes?.map(et => <option key={et.id} value={et.name} />)}
            </datalist>
          </div>
          {(form.eventTypeName && !eventTypes?.find(et => et.name === form.eventTypeName)) && (
            <div>
              <label htmlFor="event-description" className="block text-sm font-medium text-surface-300 mb-1">{t('events.description')}</label>
              <textarea id="event-description" value={form.description} onChange={e => setForm(f => ({ ...f, description: e.target.value }))} rows={12} className={textareaClass} />
            </div>
          )}
          <div className="grid grid-cols-2 gap-4">
            <div>
              <label htmlFor="event-start-date" className="block text-sm font-medium text-surface-300 mb-1">{t('events.startDate')}</label>
              <DateInput id="event-start-date" value={form.startDate} min={todayIso()} onChange={startDate => setForm(f => ({ ...f, startDate }))} className={inputClass} />
            </div>
            <div>
              <label htmlFor="event-end-date" className="block text-sm font-medium text-surface-300 mb-1">{t('events.endDate')}</label>
              <DateInput id="event-end-date" value={form.endDate} min={form.startDate || undefined} onChange={endDate => setForm(f => ({ ...f, endDate }))} className={inputClass} />
            </div>
          </div>
          {/* Wheels, not <input type="time"> (no picker for a mouse in Safari); both hours optional. */}
          <div className="grid grid-cols-2 gap-4">
            <OptionalTimeField label={t('events.startTime')} value={form.startTime} initialValue="17:00"
              onChange={startTime => setForm(f => ({ ...f, startTime }))} />
            <OptionalTimeField label={t('events.endTime')} value={form.endTime} initialValue={defaultEndFor(form.startTime)}
              onChange={endTime => setForm(f => ({ ...f, endTime }))} />
          </div>
          <div>
            <label htmlFor="event-location" className="block text-sm font-medium text-surface-300 mb-1">{t('events.location')}</label>
            <input id="event-location" value={form.location} onChange={e => setForm(f => ({ ...f, location: e.target.value }))} className={inputClass} />
          </div>
          <div className="grid grid-cols-2 gap-4">
            <div>
              <label htmlFor="event-price" className="block text-sm font-medium text-surface-300 mb-1">{t('events.price')}</label>
              <input id="event-price" type="number" step="0.01" value={form.price} onChange={e => setForm(f => ({ ...f, price: e.target.value }))} className={inputClass} />
            </div>
            <div>
              <label htmlFor="event-max-participants" className="block text-sm font-medium text-surface-300 mb-1">{t('events.maxParticipants')}</label>
              <input id="event-max-participants" type="number" value={form.maxParticipants} onChange={e => setForm(f => ({ ...f, maxParticipants: e.target.value }))} className={inputClass} />
            </div>
          </div>
          {saveError && (
            <p role="alert" className="rounded-lg bg-rose-500/10 px-3 py-2 text-sm text-rose-300">{saveError}</p>
          )}
          <div className="flex justify-end gap-3">
            <Button variant="ghost" size="sm" onClick={closeForm}>{t('actions.cancel')}</Button>
            <Button variant="primary" size="sm" onClick={handleSave} loading={createMut.isPending || updateMut.isPending} disabled={!isDirty}>{t('actions.save')}</Button>
          </div>
        </div>
      </Modal>

      <ConfirmDialog
        isOpen={!!deleteTarget}
        onClose={() => setDeleteTarget(null)}
        onConfirm={() => { if (deleteTarget) { deleteMut.mutate({ id: deleteTarget.id, force: deleteTarget.enrollmentCount > 0 }); setDeleteTarget(null) } }}
        title={t('confirm.deleteTitle')}
        message={deleteTarget && deleteTarget.enrollmentCount > 0 ? t('events.deleteEnrolledConfirm', { count: deleteTarget.enrollmentCount }) : t('confirm.delete')}
        confirmLabel={t('actions.delete')}
        danger
      />
    </div>
  )
}
