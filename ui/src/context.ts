import { createContext, useContext } from 'react'
import type { Api } from './api'
import type { AppConfig } from './config'
import type { Me } from './types'

export interface AppContext {
  api: Api
  config: AppConfig
  me: Me
  canDevelop: boolean
  canAdmin: boolean
}

export const AppContextValue = createContext<AppContext | null>(null)

export function useApp(): AppContext {
  const context = useContext(AppContextValue)
  if (!context) {
    throw new Error('useApp outside AppContextValue')
  }
  return context
}
