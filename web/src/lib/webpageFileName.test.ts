import assert from 'node:assert/strict'
import test from 'node:test'
import {resolveWebpageFileName} from './webpageFileName.js'

test('uses the fetched file name when no custom name is supplied', () => {
    assert.equal(resolveWebpageFileName('  ', 'generated-page.txt'), 'generated-page.txt')
})

test('uses a custom name with one lowercase TXT extension', () => {
    assert.equal(resolveWebpageFileName('  网页摘要  ', 'generated-page.txt'), '网页摘要.txt')
    assert.equal(resolveWebpageFileName('  网页摘要.TXT  ', 'generated-page.txt'), '网页摘要.txt')
})

test('rejects paths, Windows device names, and names without a usable stem', () => {
    for (const name of ['../摘要', '目录\\摘要', '摘:要', '摘\u0000要', 'NUL', 'COM1.notes.txt', '..', '.txt']) {
        assert.equal(resolveWebpageFileName(name, 'generated-page.txt'), null, name)
    }
    assert.equal(resolveWebpageFileName('COM10 notes', 'generated-page.txt'), 'COM10 notes.txt')
    assert.equal(resolveWebpageFileName('.notes', 'generated-page.txt'), '.notes.txt')
})

test('keeps the completed name within the platform filename byte limit', () => {
    assert.equal(resolveWebpageFileName('x'.repeat(251), 'generated-page.txt'), 'x'.repeat(251) + '.txt')
    assert.equal(resolveWebpageFileName('x'.repeat(252), 'generated-page.txt'), null)
    assert.equal(resolveWebpageFileName('页'.repeat(84), 'generated-page.txt'), null)
})
