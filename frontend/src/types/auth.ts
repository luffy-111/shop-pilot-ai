export interface User {
  id: string
  merchant_id: string | null
  username: string
  display_name: string
  role: string
  status: string
}

export interface Merchant {
  id: string
  merchant_code: string
  name: string
  status: string
  created_at: string
  updated_at: string
}

export interface Credentials {
  username: string
  password: string
}

export interface LoginResult {
  access_token: string
  token_type: string
  expires_in: number
  user: User
}

export interface DemoQuota {
  business_date: string
  time_zone: string
  daily_questions_limit: number
  used_questions: number
  remaining_questions: number
  shared: boolean
  snapshot_at: string
}
