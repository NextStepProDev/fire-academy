// Types for the architecture test that imports the prerender script (plain JS, run by node).
export interface PrerenderRoute {
  path: string
  title: string
  description: string
}

export const BASE_URL: string
export const ROUTES: PrerenderRoute[]
export function outputPath(path: string): string
export function renderRoute(template: string, route: PrerenderRoute): string
