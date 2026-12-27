import { spawn, execFileSync } from 'node:child_process'
import { once } from 'node:events'
import { copyFileSync, statSync } from 'node:fs'

const mp4 = 'target/showcase/console.mp4'
export function gif(width = 1120, fps = 16) {
  const output = 'target/showcase/console.gif'
  const filter =
    'fps=' +
    fps +
    ',scale=' +
    width +
    ':-2:flags=lanczos,split[a][b];[a]palettegen=stats_mode=diff[p];[b][p]paletteuse=dither=bayer:bayer_scale=4:diff_mode=rectangle'
  execFileSync(
    'ffmpeg',
    ['-loglevel', 'error', '-y', '-i', mp4, '-filter_complex', filter, '-loop', '0', output],
    { stdio: 'inherit' },
  )
  console.log('GIF', (statSync(output).size / 1048576).toFixed(2), 'MiB')
  copyFileSync(output, 'docs/images/console.gif')
}

export async function encode(frames) {
  const duration = frames.at(-1).time - frames[0].time
  if (duration < 10 || duration > 60) throw Error('Unexpected recording duration')
  const ff = spawn(
    'ffmpeg',
    [
      '-loglevel',
      'error',
      '-y',
      '-f',
      'image2pipe',
      '-framerate',
      '30',
      '-c:v',
      'mjpeg',
      '-i',
      '-',
      '-an',
      '-c:v',
      'libx264',
      '-preset',
      'fast',
      '-crf',
      '15',
      '-pix_fmt',
      'yuv420p',
      '-movflags',
      '+faststart',
      mp4,
    ],
    { stdio: ['pipe', 'inherit', 'inherit'], windowsHide: true },
  )
  const done = once(ff, 'close')
  let i = 0
  for (let tick = 0; tick < duration * 30; tick++) {
    while (i + 1 < frames.length && frames[i + 1].time <= frames[0].time + tick / 30) i++
    if (!ff.stdin.write(frames[i].bytes)) await once(ff.stdin, 'drain')
  }
  ff.stdin.end()
  if ((await done)[0] !== 0) throw Error('MP4 encoding failed')
  gif()
}
