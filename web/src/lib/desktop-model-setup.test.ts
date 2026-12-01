import assert from 'node:assert/strict'
import test from 'node:test'
import {normalizeModelOrigin, selectDesktopModels, type DesktopModel} from './desktop-model-setup.js'

function model(id: string, key: string, type: DesktopModel['type'], loaded = false): DesktopModel {
    return {id, key, type, loaded, name: key}
}

const models = [
    model('custom-generation', 'alpha', 'llm', true),
    model('gemma-instance', 'google/gemma-4-e4b', 'llm', true),
    model('saved-model', 'saved-model', 'llm'),
    model('embedding-instance', 'custom-embedding', 'embedding', true),
    model('text-embedding-bge-m3', 'text-embedding-bge-m3', 'embedding')
]

test('normalizes equivalent local LM Studio addresses without accepting other origins', () => {
    assert.equal(normalizeModelOrigin('  HTTP://localhost:01234/v1/  '), 'http://127.0.0.1:1234')
    assert.equal(normalizeModelOrigin('http://127.0.0.1:80'), 'http://127.0.0.1:80')
    assert.equal(normalizeModelOrigin('http://127.0.0.1'), undefined)
    assert.equal(normalizeModelOrigin('http://127.0.0.1:1234/?'), undefined)
    assert.equal(normalizeModelOrigin('http://127.0.0.1.attacker.test:1234'), undefined)
})

test('keeps an available saved choice before a loaded model and prefers loaded models before defaults', () => {
    assert.deepEqual(selectDesktopModels(models, {generationModelId: 'saved-model'}), {
        generationModelId: 'saved-model', embeddingModelId: 'embedding-instance'
    })
    assert.deepEqual(selectDesktopModels(models), {
        generationModelId: 'gemma-instance', embeddingModelId: 'embedding-instance'
    })
})

test('recognizes a saved model key when its available model is now a loaded instance', () => {
    assert.equal(selectDesktopModels(models, {generationModelId: 'alpha'}).generationModelId, 'custom-generation')
})

test('retains valid manual choices and suggests a replacement only for a missing selection', () => {
    const manual = {
        generationModelId: {id: 'custom-generation', key: 'alpha'},
        embeddingModelId: {id: 'text-embedding-bge-m3', key: 'text-embedding-bge-m3'}
    }
    const saved = {generationModelId: 'saved-model', embeddingModelId: 'embedding-instance'}
    assert.deepEqual(selectDesktopModels(models, saved, manual), {
        generationModelId: 'custom-generation', embeddingModelId: 'text-embedding-bge-m3'
    })
    const afterRemoval = models.filter(item => item.id !== manual.generationModelId.id)
    assert.deepEqual(selectDesktopModels(afterRemoval, saved, manual), {
        generationModelId: 'saved-model', embeddingModelId: 'text-embedding-bge-m3'
    })
})

test('does not retain a manual preference when LM Studio reused its instance ID for another key', () => {
    assert.equal(selectDesktopModels(models, {generationModelId: 'saved-model'}, {
        generationModelId: {id: 'custom-generation', key: 'other-model'}
    }).generationModelId, 'saved-model')
})

test('keeps the locked embedding instance ID even when only another instance or its key is available', () => {
    const alternateInstances = [
        ...models, model('embedding-new-instance', 'embedding-original-id', 'embedding', true)
    ]
    assert.equal(selectDesktopModels(alternateInstances, {}, {}, 'embedding-original-id').embeddingModelId, 'embedding-original-id')
})

test('orders equal candidates deterministically and does not fill missing types', () => {
    const alternatives = [model('z-model', 'same', 'llm', true), model('b-model', 'same', 'llm', true)]
    const expected = {generationModelId: 'b-model', embeddingModelId: ''}
    assert.deepEqual(selectDesktopModels(alternatives), expected)
    assert.deepEqual(selectDesktopModels([...alternatives].reverse()), expected)
})
