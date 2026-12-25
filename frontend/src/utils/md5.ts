/**
 * 轻量增量 MD5（RFC 1321），用于分片上传前计算整文件指纹。
 *
 * <p>为什么不引第三方依赖：前端构建在服务器上走 `pnpm install --frozen-lockfile`，
 * 为了一个哈希工具改 lockfile 不划算；这里只实现上传需要的 MD5 update/final，
 * 按 4MB 切片流式计算，不把整个文件读进内存。
 */

const SHIFT = [
  7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22,
  5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20,
  4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23,
  6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21,
]

const K = new Uint32Array(64)
for (let i = 0; i < 64; i++) {
  K[i] = Math.floor(Math.abs(Math.sin(i + 1)) * 0x100000000) >>> 0
}

export class Md5 {
  private state = new Uint32Array([0x67452301, 0xefcdab89, 0x98badcfe, 0x10325476])
  private buffer = new Uint8Array(64)
  private bufferLength = 0
  private totalBytes = 0
  private m = new Uint32Array(16)
  private finalized = false
  private digestBytes: Uint8Array | null = null

  update(data: Uint8Array): this {
    if (this.finalized) throw new Error('Md5 已经 finalize，不能继续 update')
    this.totalBytes += data.length
    let pos = 0
    if (this.bufferLength > 0) {
      const take = Math.min(64 - this.bufferLength, data.length)
      this.buffer.set(data.subarray(0, take), this.bufferLength)
      this.bufferLength += take
      pos += take
      if (this.bufferLength === 64) {
        this.process(this.buffer, 0)
        this.bufferLength = 0
      }
    }
    while (pos + 64 <= data.length) {
      this.process(data, pos)
      pos += 64
    }
    if (pos < data.length) {
      this.buffer.set(data.subarray(pos), 0)
      this.bufferLength = data.length - pos
    }
    return this
  }

  private process(block: Uint8Array, offset: number): void {
    const m = this.m
    for (let i = 0; i < 16; i++) {
      const j = offset + i * 4
      m[i] = (block[j] | (block[j + 1] << 8) | (block[j + 2] << 16) | (block[j + 3] << 24)) >>> 0
    }
    let a = this.state[0]
    let b = this.state[1]
    let c = this.state[2]
    let d = this.state[3]
    for (let i = 0; i < 64; i++) {
      let f: number
      let g: number
      if (i < 16) {
        f = (b & c) | (~b & d)
        g = i
      } else if (i < 32) {
        f = (d & b) | (~d & c)
        g = (5 * i + 1) % 16
      } else if (i < 48) {
        f = b ^ c ^ d
        g = (3 * i + 5) % 16
      } else {
        f = c ^ (b | ~d)
        g = (7 * i) % 16
      }
      const sum = (a + (f >>> 0) + K[i] + m[g]) >>> 0
      const rotated = ((sum << SHIFT[i]) | (sum >>> (32 - SHIFT[i]))) >>> 0
      const nextD = d
      d = c
      c = b
      b = (b + rotated) >>> 0
      a = nextD
    }
    this.state[0] = (this.state[0] + a) >>> 0
    this.state[1] = (this.state[1] + b) >>> 0
    this.state[2] = (this.state[2] + c) >>> 0
    this.state[3] = (this.state[3] + d) >>> 0
  }

  private finalize(): Uint8Array {
    if (this.digestBytes) return this.digestBytes
    this.finalized = true
    const bitLen = this.totalBytes * 8
    this.buffer[this.bufferLength++] = 0x80
    if (this.bufferLength > 56) {
      this.buffer.fill(0, this.bufferLength, 64)
      this.process(this.buffer, 0)
      this.bufferLength = 0
    }
    this.buffer.fill(0, this.bufferLength, 56)
    const lo = bitLen % 0x100000000
    const hi = Math.floor(bitLen / 0x100000000)
    for (let i = 0; i < 4; i++) {
      this.buffer[56 + i] = (lo >>> (8 * i)) & 0xff
      this.buffer[60 + i] = (hi >>> (8 * i)) & 0xff
    }
    this.process(this.buffer, 0)
    const out = new Uint8Array(16)
    for (let i = 0; i < 4; i++) {
      const word = this.state[i]
      out[i * 4] = word & 0xff
      out[i * 4 + 1] = (word >>> 8) & 0xff
      out[i * 4 + 2] = (word >>> 16) & 0xff
      out[i * 4 + 3] = (word >>> 24) & 0xff
    }
    this.digestBytes = out
    return out
  }

  hex(): string {
    const bytes = this.finalize()
    let out = ''
    for (let i = 0; i < bytes.length; i++) out += bytes[i].toString(16).padStart(2, '0')
    return out
  }
}

/** 按 4MB 切片增量计算文件 MD5；onProgress 回调 0–100（哈希进度）。 */
export async function md5File(file: Blob, onProgress?: (percent: number) => void): Promise<string> {
  const hasher = new Md5()
  const sliceSize = 4 * 1024 * 1024
  if (file.size === 0) {
    onProgress?.(100)
    return hasher.hex()
  }
  for (let offset = 0; offset < file.size; offset += sliceSize) {
    const end = Math.min(offset + sliceSize, file.size)
    const buffer = await file.slice(offset, end).arrayBuffer()
    hasher.update(new Uint8Array(buffer))
    onProgress?.(Math.min(100, Math.round((end / file.size) * 100)))
  }
  return hasher.hex()
}
