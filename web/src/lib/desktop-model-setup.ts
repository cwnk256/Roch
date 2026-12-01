export interface DesktopModel {
    id: string
    key: string
    name: string
    type: 'llm' | 'embedding'
    loaded: boolean
}

export interface DesktopModelSelection {
    generationModelId: string
    embeddingModelId: string
}

export type DesktopModelIdentity = Pick<DesktopModel, 'id' | 'key'>
export type ManualModelSelection = Partial<Record<keyof DesktopModelSelection, DesktopModelIdentity>>

export function normalizeModelOrigin(address: string): string | undefined {
    const match = /^http:\/\/(?:localhost|127\.0\.0\.1):(\d+)(?:\/|\/v1\/?)?$/i.exec(address.trim())
    if (!match) return undefined
    const port = Number(match[1])
    return port > 0 && port <= 65535 ? `http://127.0.0.1:${port}` : undefined
}

const defaultModelKeys = {llm: 'google/gemma-4-e4b', embedding: 'text-embedding-bge-m3'}

function compareIds(left: string, right: string): number {
    return left < right ? -1 : left > right ? 1 : 0
}

export function selectDesktopModels(
    models: DesktopModel[],
    saved: Partial<DesktopModelSelection> = {},
    manual: ManualModelSelection = {},
    lockedEmbeddingId?: string
): DesktopModelSelection {
    function choose(type: DesktopModel['type'], savedId?: string, manualModel?: DesktopModelIdentity): string {
        const preferredKey = defaultModelKeys[type]
        const candidates = models.filter(model => model.type === type).sort((left, right) =>
            Number(right.loaded) - Number(left.loaded) ||
            Number(right.key === preferredKey) - Number(left.key === preferredKey) ||
            compareIds(left.key, right.key) || compareIds(left.id, right.id)
        )
        return candidates.find(model => model.id === manualModel?.id && model.key === manualModel.key)?.id ??
            candidates.find(model => model.id === savedId)?.id ??
            candidates.find(model => model.key === savedId)?.id ?? candidates[0]?.id ?? ''
    }

    return {
        generationModelId: choose('llm', saved.generationModelId, manual.generationModelId),
        embeddingModelId: lockedEmbeddingId ?? choose('embedding', saved.embeddingModelId, manual.embeddingModelId)
    }
}
