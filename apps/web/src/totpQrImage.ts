class TotpImageError extends Error {}

function parseTotpQr(text: string) {
  let secret = text.trim()
  let accountName = ''
  let displayName = ''
  if (secret.toLowerCase().startsWith('otpauth://')) {
    const uri = new URL(secret)
    if (uri.host.toLowerCase() !== 'totp') {
      throw new TotpImageError('请选择按时间生成验证码的 TOTP 二维码。')
    }
    const params = uri.searchParams
    for (const [name, value] of Object.entries({ algorithm: 'SHA1', digits: '6', period: '30' })) {
      const values = params.getAll(name)
      if (values.length && (values.length !== 1 || values[0]?.toUpperCase() !== value)) {
        throw new TotpImageError('当前仅支持 SHA-1 算法、6 位验证码和 30 秒周期。')
      }
    }
    const secrets = params.getAll('secret')
    secret = secrets.length === 1 ? (secrets[0] ?? '') : ''
    const label = decodeURIComponent(uri.pathname.slice(1))
    const separator = label.indexOf(':')
    accountName = label.slice(separator + 1).trim()
    const issuer = separator >= 0 ? label.slice(0, separator).trim() : ''
    displayName = params.get('issuer')?.trim() || issuer || accountName
  }
  const normalized = secret.trim().toUpperCase().replace(/ /g, '')
  const key = normalized.replace(/=+$/, '')
  const expectedPadding = (8 - key.length % 8) % 8
  if (
    !/^[A-Z2-7]+$/.test(key) || key.length > 2000 ||
    ![0, 1, 3, 4, 6].includes(expectedPadding) ||
    (normalized !== key && normalized.length - key.length !== expectedPadding)
  ) {
    throw new TotpImageError('二维码中没有有效的 TOTP 密钥。请选择绑定验证器时提供的二维码。')
  }
  return { secret: key, accountName, displayName }
}

export async function readTotpQrImage(file: File) {
  if (!['image/png', 'image/jpeg', 'image/webp'].includes(file.type)) {
    throw new TotpImageError('请选择 PNG、JPG 或 WebP 图片。')
  }
  if (file.size > 10 * 1024 * 1024) throw new TotpImageError('图片超过 10 MB，请裁剪后重试。')

  const image = new Image()
  const url = URL.createObjectURL(file)
  try {
    image.src = url
    await image.decode()
    const scale = Math.min(1, 2048 / Math.max(image.naturalWidth, image.naturalHeight))
    const canvas = document.createElement('canvas')
    canvas.width = Math.max(1, Math.round(image.naturalWidth * scale))
    canvas.height = Math.max(1, Math.round(image.naturalHeight * scale))
    const context = canvas.getContext('2d')!
    context.fillStyle = 'white'
    context.fillRect(0, 0, canvas.width, canvas.height)
    context.drawImage(image, 0, 0, canvas.width, canvas.height)
    const pixels = context.getImageData(0, 0, canvas.width, canvas.height)
    const { default: jsQR } = await import('jsqr')
    const qr = jsQR(pixels.data, pixels.width, pixels.height)
    if (!qr) throw new TotpImageError('未识别到二维码，请裁剪并保留完整、清晰的二维码后重试。')
    return parseTotpQr(qr.data)
  } catch (error) {
    if (error instanceof TotpImageError) throw error
    throw new TotpImageError('无法读取图片或二维码内容，请重新选择图片。')
  } finally {
    URL.revokeObjectURL(url)
  }
}
