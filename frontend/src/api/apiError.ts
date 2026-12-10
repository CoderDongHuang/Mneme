export class ApiError extends Error {
  status: number
  payload?: { code?: string | null; message?: string; [key: string]: unknown }

  constructor(message: string, status: number, payload?: ApiError['payload']) {
    super(message)
    this.name = 'ApiError'
    this.status = status
    this.payload = payload
  }
}
