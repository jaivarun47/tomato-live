import { useEffect, useRef, useState } from 'react'
import { Activity, Download, Play, Square } from 'lucide-react'
import { ApiError, errorText, type Api } from './api'
import type { DemoSession, ProfileName, RunCounts, RunLatency, RunProgress, SimulationCatalog, SimulationRun } from './types'
import { Alert, Button, Card, Empty, Field, humanize, money, shortId } from './ui'

const profileNames: Record<ProfileName, string> = { SMOKE: 'Smoke', G2: 'G2', EVALUATION: 'Evaluation', STRESS: 'Stress' }
const stages = [
  ['submitted', 'Submitted', '#688271'], ['paid', 'Paid', '#8e7836'], ['ready', 'Ready', '#b0513a'],
  ['assigned', 'Assigned', '#42728f'], ['pickedUp', 'Picked up', '#84578d'], ['delivered', 'Delivered', '#1b5e3b'],
] as const
const seconds = (ms?: number | null) => ms == null ? 'Unavailable' : ms < 1000 ? ms + ' ms' : (ms / 1000).toFixed(1) + ' s'
const measurable = (metric?: RunLatency | null) => metric
  ? seconds(metric.p95Millis) + ' p95 · ' + metric.samples + ' samples' : 'Unavailable'
const active = (run?: SimulationRun) => run && ['QUEUED', 'RUNNING', 'CANCELLING', 'FINALIZING'].includes(run.state)

export function Simulator({ api, session, setup }: { api: Api; session?: DemoSession; setup: () => void }) {
  if (!session) return <div className="single-column"><Card title="Restricted Admin required" icon={<Activity size={19} />}>
    <div className="stack"><p className="hint">Start a demo session to run a workload or review its reports.</p>
      <Button onClick={setup}>Enter invitation</Button></div></Card></div>
  return <SimulationWorkspace api={api} session={session} />
}

function SimulationWorkspace({ api, session }: { api: Api; session: DemoSession }) {
  const [catalog, setCatalog] = useState<SimulationCatalog>()
  const [run, setRun] = useState<SimulationRun>()
  const [profileName, setProfileName] = useState<ProfileName>('SMOKE')
  const [aiRequested, setAiRequested] = useState(false)
  const [selected, setSelected] = useState('')
  const [busy, setBusy] = useState<'start' | 'cancel'>()
  const [confirming, setConfirming] = useState('')
  const [loadingError, setLoadingError] = useState('')
  const [error, setError] = useState('')
  const mutation = useRef<AbortController | null>(null)
  const retry = useRef<{ requestId: string; profile: ProfileName; aiRequested: boolean } | null>(null)
  const profile = catalog?.profiles.find(({ name }) => name === profileName)
  const report = run?.report
  const sample = report?.lastCheckpoint ?? run?.progress
  const counts = report?.counts ?? sample?.counts

  useEffect(() => () => mutation.current?.abort(), [])
  useEffect(() => {
    const controller = new AbortController()
    let timer: ReturnType<typeof setTimeout>
    async function poll() {
      try {
        const value = await api.simulations(session.token, controller.signal)
        const id = selected || value.reports[0]?.id
        const latest = id ? await api.simulation(id, session.token, controller.signal) : undefined
        if (!controller.signal.aborted && !mutation.current) {
          setCatalog(value)
          setRun(latest)
          setLoadingError('')
        }
      } catch (failure) {
        if (!controller.signal.aborted) setLoadingError(failure instanceof ApiError && failure.status === 404
          ? 'The Simulator is disabled on this server.' : errorText(failure))
      } finally {
        if (!controller.signal.aborted) timer = setTimeout(() => void poll(), 1800)
      }
    }
    void poll()
    return () => { controller.abort(); clearTimeout(timer) }
  }, [api, session.token, selected])

  async function mutate(kind: 'start' | 'cancel') {
    if (mutation.current || (kind === 'start' && !profile) || (kind === 'cancel' && !run)) return
    const controller = new AbortController()
    mutation.current = controller
    setBusy(kind)
    setError('')
    try {
      const config = retry.current?.profile === profileName && retry.current.aiRequested === aiRequested
        ? retry.current : { requestId: crypto.randomUUID(), profile: profileName, aiRequested }
      if (kind === 'start') retry.current = config
      const result = kind === 'start'
        ? await api.startSimulation(config, session.token, controller.signal)
        : await api.cancelSimulation(run!.id, session.token, controller.signal)
      if (!controller.signal.aborted) {
        retry.current = null
        setSelected(result.id)
        setRun(result)
        setConfirming('')
      }
    } catch (failure) {
      if (!controller.signal.aborted) setError(errorText(failure))
    } finally {
      if (mutation.current === controller) mutation.current = null
      if (!controller.signal.aborted) setBusy(undefined)
    }
  }

  function exportReport(value: SimulationRun) {
    const url = URL.createObjectURL(new Blob([JSON.stringify(value, null, 2)], { type: 'application/json' }))
    const link = document.createElement('a')
    link.href = url
    link.download = 'tomato-simulation-' + value.id + '.json'
    link.click()
    setTimeout(() => URL.revokeObjectURL(url), 1000)
  }

  const locked = Boolean(busy || active(run) || catalog?.slotOccupied)
  return <div className="stack">
    <Card title="Workload setup" icon={<Activity size={19} />}>
      {loadingError && <Alert>{loadingError}</Alert>}
      {catalog && profile && <div className="stack">
        <div className="sim-setup">
          <Field title="Workload profile"><select value={profileName} disabled={locked} onChange={(event) =>
            setProfileName(event.target.value as ProfileName)}>{catalog.profiles.map((item) =>
            <option key={item.name} value={item.name}>{profileNames[item.name]}</option>)}</select></Field>
          <p className="hint">{profile.orders} orders in {profile.submissionSeconds}s · {profile.riders} riders of capacity {profile.riderCapacity}
            {' · '}{profile.restaurants} restaurants · {profile.customers} customers</p>
        </div>
        <label className="sim-checkbox"><input type="checkbox" checked={aiRequested} disabled={locked || !catalog.globalAiEnabled}
          onChange={(event) => setAiRequested(event.target.checked)} />Permit AI for up to {profile.supportSamples} support samples</label>
        <p className="hint">{catalog.globalAiEnabled ? 'The support provider still applies its normal limits and fallback.'
          : 'Global AI is off. Support samples use deterministic answers.'}</p>
        {catalog.slotOccupied && !active(run) && <p className="hint">A workload holds the shared slot through verified cleanup.</p>}
        {error && <Alert>{error}</Alert>}
        <div className="button-row"><Button busy={busy === 'start'} disabled={locked || Boolean(loadingError)}
          onClick={() => void mutate('start')}><Play size={16} />Start simulation</Button></div>
      </div>}
      {!catalog && !loadingError && <Empty title="Loading Simulator" detail="Checking available workload profiles." />}
    </Card>
    {catalog && catalog.reports.length > 0 && <Card title="Session reports">
      <Field title="Select a run"><select value={selected || catalog.reports[0]?.id} disabled={Boolean(busy)} onChange={(event) => {
        setConfirming('')
        setSelected(event.target.value)
      }}>{catalog.reports.map((item) => <option key={item.id} value={item.id}>
        {profileNames[item.profile]} · {shortId(item.id)} · {humanize(item.state)}</option>)}</select></Field>
    </Card>}
    {run && <Card title={profileNames[run.profile.name] + ' run · ' + shortId(run.id)}
      aside={<span className="badge"><span className="dot" />{humanize(run.state)}</span>}>
      <div className="stack">
        <p className="hint">Inference preference: {run.aiRequested ? 'AI permitted' : 'Deterministic'}
          {' · '}Cleanup: <strong>{run.cleanedAt ? 'Verified' : report ? 'Pending verification' : 'Awaiting final audit'}</strong></p>
        {run.reason && <p className="hint">{humanize(run.reason)}</p>}
        {(['QUEUED', 'RUNNING'].includes(run.state) || report) && <div className="button-row">
          {report
            ? <Button variant="secondary" onClick={() => exportReport(run)}><Download size={16} />Export JSON report</Button>
            : <Button variant="secondary" busy={busy === 'cancel'} disabled={confirming === run.id}
              onClick={() => setConfirming(run.id)}><Square size={15} />Cancel simulation</Button>}
        </div>}
        {confirming === run.id && ['QUEUED', 'RUNNING'].includes(run.state) && <div className="offer">
          <p>Cancel this run and retain its partial report?</p>
          <div className="button-row"><Button busy={busy === 'cancel'} onClick={() => void mutate('cancel')}>Confirm cancellation</Button>
            <Button variant="secondary" disabled={busy === 'cancel'} onClick={() => setConfirming('')}>Keep running</Button></div>
        </div>}
        {counts && <RunStatistics counts={counts} sample={sample} target={run.profile.orders} audited={Boolean(report)} />}
        {report && <div className="stack">
          <h3>Independent audit</h3>
          <dl className="sim-metrics">
            <Metric label="Orders / verified payments" value={money(report.orderTotal) + ' / ' + money(report.paidTotal)} />
            <Metric label="Duplicate assignments" value={report.duplicateAssignments} />
            <Metric label="Duplicate payments" value={report.duplicatePayments} />
            <Metric label="Invalid payment amounts" value={report.invalidPaymentAmounts} />
            <Metric label="Historical capacity violations" value={report.historicalCapacityViolations} />
            <Metric label="Peak historical occupancy" value={report.peakHistoricalOccupancy} />
          </dl>
          {run.state !== 'COMPLETED' && <p className="hint">Partial report. Order and reservation totals are from the final audit.
            Request and latency samples are from the last recorded checkpoint.</p>}
        </div>}
      </div>
    </Card>}
  </div>
}

function Metric({ label, value }: { label: string; value: string | number }) {
  return <div><dt>{label}</dt><dd>{value}</dd></div>
}

function RunStatistics({ counts, sample, target, audited }: {
  counts: RunCounts; sample?: RunProgress | null; target: number; audited: boolean
}) {
  const percent = Math.round(100 * counts.delivered / target)
  const requests = sample && Object.values(sample.requests).reduce((total, count) => total + count, 0)
  return <div className="stack">
    <div className="sim-progress"><progress aria-label="Order completion" max={target} value={counts.delivered} />
      <strong>{percent}%</strong><small>{target - counts.delivered} remaining</small></div>
    <dl className="sim-metrics">{stages.map(([key, label]) => <Metric key={key} label={label} value={counts[key]} />)}</dl>
    {sample && <LifecycleChart timeline={sample.timeline} total={target} />}
    <dl className="sim-metrics">
      <Metric label="Elapsed workload" value={seconds(sample?.elapsedMillis)} />
      <Metric label="Measured submission window" value={seconds(sample?.submissionMillis)} />
      <Metric label="Drain after last submission" value={seconds(sample?.drainMillis)} />
      <Metric label="Outstanding dispatch jobs" value={counts.outstandingJobs} />
      <Metric label="Active reservations" value={counts.activeReservations} />
      {!audited && <Metric label="Observed duplicate assignments" value={counts.duplicateAssignments ?? 'Unavailable'} />}
      {!audited && <Metric label="Observed historical capacity violations" value={counts.historicalCapacityViolations ?? 'Unavailable'} />}
      <Metric label="Operations recorded" value={requests ?? 'Unavailable'} />
      <Metric label="Tracking HTTP requests" value={sample ? sample.requests.trackingHttp ?? 0 : 'Unavailable'} />
      <Metric label="Unexpected failures" value={sample?.unexpectedFailures ?? 'Unavailable'} />
      <Metric label="Expired offer responses" value={sample?.expiredOfferResponses ?? 'Unavailable'} />
      <Metric label="Tracking HTTP connection" value={measurable(sample?.trackingConnect)} />
      <Metric label="READY to offer discovery" value={measurable(sample?.offerDiscovery)} />
      <Metric label="READY to assignment" value={measurable(sample?.assignment)} />
      <Metric label="Placement to delivery" value={measurable(sample?.completion)} />
      <Metric label="Assignment to simulated delivery" value={measurable(sample?.simulatedTrip)} />
      <Metric label="Redis position to SSE" value={measurable(sample?.ssePropagation)} />
      <Metric label="SSE opened / terminal closures" value={sample ? sample.streamsOpened + ' / ' + sample.terminalClosures : 'Unavailable'} />
      <Metric label="AI / fallback support responses" value={sample ? sample.aiResponses + ' / ' + sample.fallbackResponses : 'Unavailable'} />
    </dl>
    <p className="hint">Lifecycle operations run inside the application. Tracking uses loopback HTTP. Delivery times include simulated travel.</p>
  </div>
}

function LifecycleChart({ timeline, total }: { timeline: RunProgress['timeline']; total: number }) {
  const canvas = useRef<HTMLCanvasElement>(null)
  const duration = Math.max(1, timeline.at(-1)?.elapsedMillis ?? 0)
  useEffect(() => {
    const context = canvas.current?.getContext('2d')
    if (!context) return
    context.clearRect(0, 0, 900, 160)
    for (let row = 0; row < 5; row++) {
      context.strokeStyle = '#e3e7df'
      context.beginPath()
      context.moveTo(0, row * 38 + 4)
      context.lineTo(900, row * 38 + 4)
      context.stroke()
    }
    stages.forEach(([key, , color]) => {
      context.beginPath()
      context.moveTo(0, 156)
      timeline.forEach(({ elapsedMillis, counts }) => context.lineTo(898 * elapsedMillis / duration, 156 - 152 * counts[key] / total))
      context.strokeStyle = color
      context.lineWidth = 2
      context.stroke()
    })
  }, [timeline, total, duration])
  return <figure className="sim-chart">
    <figcaption>Order lifecycle over time</figcaption>
    <canvas ref={canvas} width={900} height={160} role="img" aria-label="Cumulative order counts through each lifecycle stage" />
    <div className="sim-chart-axis"><span>0 s</span><span>{seconds(duration)}</span></div>
    <ul>{stages.map(([key, label, color]) => <li key={key} style={{ '--series-color': color } as React.CSSProperties}>{label}</li>)}</ul>
  </figure>
}
