import assert from 'node:assert/strict'
import test from 'node:test'
import {createSSRApp, h} from 'vue'
import {renderToString} from 'vue/server-renderer'
import {createServer} from 'vite'

test('review locates missing evidence, conflicts and uncertain OCR in their original sections', async () => {
    const server = await createServer({optimizeDeps: {noDiscovery: true}, server: {middlewareMode: true, ws: false}})
    try {
        const {reportReviewItems} = await server.ssrLoadModule('/src/lib/report-review.ts')
        const reader = (await server.ssrLoadModule('/src/components/ReportReader.vue')).default
        const claim = (id: string, status: string, evidenceIds: string[]) =>
            ({claimId: id, text: id, supportStatus: status, evidenceIds, reason: '', automatic: true})
        const report = {
            schemaVersion: 'v2', title: '核验', summary: '', summaryClaimIds: ['missing'],
            sections: [{title: '事实', content: '', claims: [
                claim('safe', 'SUPPORTED', ['s']), claim('missing', 'INSUFFICIENT', []),
                claim('scan', 'SUPPORTED', ['o']), claim('conflict', 'CONFLICT', ['q'])
            ]}],
            evidenceSnapshots: [
                {evidenceId: 's', fileName: 'A.pdf', documentId: 'a', chunkId: 'x', sourceStatus: 'MATCHED'},
                {evidenceId: 'o', fileName: 'A.pdf', documentId: 'a', chunkId: 'y', pageStart: 3,
                    sourceStatus: 'MATCHED', ocr: {reviewRequired: true}},
                {evidenceId: 'q', fileName: 'B.txt', documentId: 'b', chunkId: 'z', sourceStatus: 'QUOTE_MISMATCH'}
            ],
            currentSources: {o: {originalAvailable: true}, q: {originalAvailable: false}}
        }
        const items = reportReviewItems(report)
        assert.deepEqual(items.map((item: {text: string}) => item.text), ['missing', 'scan', 'conflict'])
        assert.deepEqual(items[1].reasons, ['OCR 需复核'])
        assert.deepEqual(items[2].reasons, ['与原文冲突', '引文不匹配'])
        assert.equal(items[1].sectionIndex, 0)
        assert.equal(items[1].itemIndex, 2)
        assert.deepEqual(reportReviewItems({title: '旧报告', sections: [], summary: ''}), [])
        const html = await renderToString(createSSRApp({render: () => h(reader, {report})}))
        assert.ok(html.includes('待复核（3）'))
    } finally {
        await server.close()
    }
})

test('a missing comparison cell and a possible conflict lead to their matrix row and conclusion', async () => {
    const server = await createServer({optimizeDeps: {noDiscovery: true}, server: {middlewareMode: true, ws: false}})
    try {
        const {reportReviewItems} = await server.ssrLoadModule('/src/lib/report-review.ts')
        const report = {
            schemaVersion: 'v2', title: '比较', summary: '', configuration: {sections: [{sectionId: 'matrix'}, {sectionId: 'conflicts'}]},
            sections: [{title: '矩阵', content: ''}, {title: '疑似矛盾', content: ''}],
            comparison: {documents: [{documentId: 'd', fileName: '材料'}], rows: [
                {dimension: '周期', cells: []},
                {dimension: '预算', cells: [{documentId: 'd', status: 'NOT_FOUND', facts: []}]}
            ], conclusions: [{kind: 'POSSIBLE_CONFLICT', dimension: '周期', text: '周期不同', claimIds: []}]}
        }
        const items = reportReviewItems(report)
        assert.equal(items.length, 2)
        assert.equal(items[0].dimensionIndex, 1)
        assert.equal(items[1].sectionIndex, 1)
        assert.equal(items[1].text, '周期不同')
    } finally {
        await server.close()
    }
})
