import { useNavigate } from 'react-router-dom'
import { App, Button, Upload, Progress, Tooltip } from 'antd'
import { ChevronDown, X, Pause, Play, Check, RotateCw, FolderUp, ListChecks } from 'lucide-react'
import { bytes, Application, prefs, tr, appName, useSpaces } from './api'
import { queue, control, phases, showQueue, type Job } from './queue'

function eta(seconds: number) {
  const n = Math.ceil(seconds)
  if (n < 60) return n + 's'
  if (n < 3600) return Math.floor(n / 60) + 'm ' + n % 60 + 's'
  return Math.floor(n / 3600) + 'h ' + Math.floor(n / 60) % 60 + 'm'
}

export function Transfers({ apps, panel = false }: { apps: Application[]; panel?: boolean }) {
  const space = useSpaces()
  const app = prefs(s => s.app)
  const navigate = useNavigate()
  function locate(job: Job) {
    showQueue(false)
    const dest = job.target
    if (dest.mode === 'DIRECT') {
      navigate('/explorer?' + new URLSearchParams({ storageId:dest.storageId, bucket:dest.bucket, path:dest.path }))
    } else {
      prefs.setState({app:dest.appId})
      navigate('/', { state:{fileId:job.fileId, appId:dest.appId} })
    }
  }
  const jobs = queue((s) => s.jobs).filter(j => panel || !app || j.target.mode === 'DIRECT' || j.target.appId === app)
  const { message } = App.useApp()
  const doIt = (j: Job, action: string, file?: File) =>
    control(j, action, file).catch((e) => message.error(e.message))
  const canPause = (j: Job) => j.phase === 'WAITING' || (j.phase === 'UPLOADING' &&
    (j.target.mode === 'DIRECT' ? !!j.checksum : !!j.task?.canPause))
  const paused = jobs.filter(j => j.phase === 'PAUSED')
  const pausable = jobs.filter(canPause)
  const finished = new Set(jobs.filter(j => ['COMPLETED', 'SKIPPED', 'CANCELED'].includes(j.phase)))
  return (
    <section className={panel ? 'queue' : 'surface'}>
      <div className="line spaced">
        <b className="grow">
          {tr('传输任务', 'Transfers')} · {jobs.length}
        </b>
        {panel && <Button type="text" onClick={() => showQueue(false)} icon={<ChevronDown />} />}
      </div>
      <div className="queue-actions">
        <Button type="text" icon={<Pause size={15}/>} disabled={!pausable.length}
          onClick={() => pausable.forEach(j => doIt(j, 'pause'))}>
          {tr('全部暂停', 'Pause all')}
        </Button>
        <Button type="text" icon={<Play size={15}/>} disabled={!paused.length}
          onClick={() => paused.forEach(j => doIt(j, 'resume'))}>
          {tr('全部继续', 'Resume all')}
        </Button>
        <Button type="text" icon={<ListChecks size={17}/>} disabled={!finished.size}
          onClick={() => queue.setState(s => ({ jobs: s.jobs.filter(j => !finished.has(j)) }))}>
          {tr('清除已结束', 'Clear finished')}
        </Button>
      </div>
      <div className="queue-scroll">
        {!jobs.length && <div className="blank">{tr('还没有传输任务', 'No transfers yet')}</div>}
        {jobs.map((j) => (
          <div className="job" data-phase={j.phase} key={j.key}>
            <div className="line">
              {j.phase === 'COMPLETED' || j.target.mode === 'DIRECT'
                ? <button type="button" className="grow ellipsis job-link" title={tr('查看位置','Show location')}
                    onClick={() => locate(j)}>{j.name}</button>
                : <b className="grow ellipsis">{j.name}</b>}
              {canPause(j) && (
                <Button
                  size="small"
                  type="text"
                  onClick={() => doIt(j, 'pause')}
                  icon={<Pause size={16} />}
                />
              )}
              {['RESTORE', 'FAILED', 'PAUSED'].includes(j.phase) &&
                (j.file ? (
                  <Button
                    size="small"
                    type="text"
                    onClick={() => doIt(j, 'resume')}
                    icon={j.phase === 'FAILED' ? <RotateCw size={16} /> : <Play size={16} />}
                  />
                ) : (
                  <Upload
                    showUploadList={false}
                    beforeUpload={(file) => {
                      doIt(j, 'resume', file)
                      return false
                    }}
                  >
                    <Button size="small" icon={<FolderUp size={15} />}>
                      {tr('选择文件', 'Choose file')}
                    </Button>
                  </Upload>
                ))}
              {j.phase === 'COMPLETED' ? (
                <Check size={18} color="#23ae88" />
              ) : (
                !['CANCELED', 'CANCELING', 'MERGING', 'CHECKING', 'SKIPPED'].includes(j.phase) && (
                  <Button size="small" type="text" onClick={() => doIt(j, 'cancel')} icon={<X size={16} />} />
                )
              )}
            </div>
            <Progress
              percent={j.phase === 'COMPLETED' ? 100 : Math.min(99, j.progress?.percent || 0)}
              status={j.phase === 'FAILED' ? 'exception' : ['UPLOADING','MERGING','CHECKING'].includes(j.phase) ? 'active' : j.phase === 'COMPLETED' ? 'success' : 'normal'}
              size="small"
              showInfo={false}
            />
            <div className="line">
              <small className="grow">
                <span className="job-target">{j.target.mode === 'DIRECT'
                  ? [space(j.target.storageId, j.target.bucket), j.target.path].filter(Boolean).join(' / ')
                  : appName(apps, j.target.appId) + ' / ' + (j.target.label || j.target.space)}</span> · {phases()[j.phase]}{' '}
                {j.progress && (j.phase === 'COMPLETED' ? 100 : Math.min(99,Math.floor(j.progress.percent*10)/10)) + '%'}
              </small>
              {j.error && (
                <Tooltip title={j.error}>
                  <small className="danger ellipsis">{j.error}</small>
                </Tooltip>
              )}
            </div>
            {j.progress && j.phase === 'UPLOADING' && <small className="job-stats">
              <span title={tr('服务端已确认 ', 'Confirmed ') + bytes(j.progress.confirmedBytes)}>
                {bytes(j.progress.uploadedBytes)} / {bytes(j.progress.totalBytes)}
              </span>
              {j.progress.uploadedBytes >= j.progress.totalBytes
                ? <span>{tr('等待确认','Awaiting confirmation')} · {j.progress.completedParts}/{j.progress.totalParts}</span>
                : j.progress.speed > 0
                  ? <span><strong>{bytes(j.progress.speed)}/s</strong>{j.progress.remainingSeconds
                    ? ' · ' + tr('约 ', '~') + eta(j.progress.remainingSeconds) : ''}</span>
                  : <span>{tr('等待传输','Waiting for data')}</span>}
            </small>}
          </div>
        ))}
      </div>
    </section>
  )
}
