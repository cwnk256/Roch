import {readerSources, statusLabel, type Claim, type Report} from './report'

export const conclusionSections: Record<string, string> = {
    COMMON: 'commonalities', DIFFERENT: 'differences', INCOMPARABLE: 'differences',
    KEY_DATA: 'key_data', POSSIBLE_CONFLICT: 'conflicts'
}

export interface ReportReviewItem {
    target: string
    sectionIndex: number
    itemIndex: number
    dimensionIndex?: number
    text: string
    reasons: string[]
    evidenceIds: string[]
}

export function reportReviewItems(report: Report): ReportReviewItem[] {
    if (report.schemaVersion !== 'v2') return []
    const sources = readerSources(report)
    const allClaims = report.sections.flatMap(section => section.claims ?? []).concat(report.summaryClaims ?? [])
    const claims = new Map(allClaims.map(claim => [claim.claimId, claim]))
    const items: ReportReviewItem[] = []
    const seen = new Set<string>()
    const documentNames = new Map(report.comparison?.documents.map(doc => [doc.documentId, doc.fileName]))

    function addClaim(claim: Claim | undefined, sectionIndex: number, itemIndex: number, dimensionIndex?: number, unverified = false) {
        if (!claim || seen.has(claim.claimId)) return
        const reasons = new Set<string>()
        if (claim.supportStatus !== 'SUPPORTED') reasons.add(statusLabel(claim.supportStatus || 'INSUFFICIENT'))
        if (unverified) reasons.add('比较字段未核验')
        const evidenceIds = [...new Set(claim.evidenceIds ?? [])]
        if (!evidenceIds.length && !reasons.size) reasons.add('缺少引文')
        for (const id of evidenceIds) {
            const snapshot = sources.get(id)?.snapshot
            if (!snapshot) reasons.add('缺少证据快照')
            if (snapshot?.sourceStatus === 'QUOTE_MISMATCH' || snapshot?.sourceStatus === 'SOURCE_UNAVAILABLE')
                reasons.add(statusLabel(snapshot.sourceStatus))
            if (snapshot?.ocr?.reviewRequired) reasons.add('OCR 需复核')
        }
        if (reasons.size) {
            seen.add(claim.claimId)
            items.push({target: 'claim-' + claim.claimId, sectionIndex, itemIndex, dimensionIndex,
                text: claim.text, reasons: [...reasons], evidenceIds})
        }
    }

    report.sections.forEach((section, sectionIndex) => {
        const sectionId = report.configuration?.sections?.[sectionIndex]?.sectionId
        const comparison = report.comparison
        if (!comparison || !sectionId) {
            section.claims?.forEach((claim, index) => addClaim(claim, sectionIndex, index))
        } else if (sectionId === 'matrix') {
            comparison.rows.forEach((row, dimensionIndex) => {
                for (const cell of row.cells) {
                    if (cell.status !== 'FOUND' && !cell.facts.length) {
                        items.push({target: 'cell-' + cell.documentId, sectionIndex, itemIndex: 0, dimensionIndex,
                            text: row.dimension + ' · ' + (documentNames.get(cell.documentId) || cell.documentId),
                            reasons: [statusLabel(cell.status)], evidenceIds: []})
                    }
                    for (const fact of cell.facts)
                        addClaim(claims.get(fact.claimId), sectionIndex, 0, dimensionIndex, !fact.verified)
                }
            })
        } else {
            const conclusions = comparison.conclusions.filter(item => conclusionSections[item.kind] === sectionId)
            conclusions.forEach((conclusion, itemIndex) => {
                if (conclusion.kind === 'POSSIBLE_CONFLICT') {
                    const evidenceIds = conclusion.claimIds.flatMap(id => claims.get(id)?.evidenceIds ?? [])
                    items.push({target: 'conclusion-' + itemIndex, sectionIndex, itemIndex, text: conclusion.text,
                        reasons: [statusLabel(conclusion.kind)], evidenceIds: [...new Set(evidenceIds)]})
                }
                for (const id of conclusion.claimIds) addClaim(claims.get(id), sectionIndex, itemIndex)
            })
        }
    })
    const summaryIds = new Set([...(report.summaryClaimIds ?? []), ...(report.summaryClaims ?? []).map(claim => claim.claimId)])
    Array.from(summaryIds).forEach((id, index) => addClaim(claims.get(id), -1, index))
    return items
}
