const MAX_FILE_NAME_BYTES = 255
const INVALID_FILE_NAME_CHARACTER = /[<>:"\/\\|?*\u0000-\u001f\u007f]/u
const WINDOWS_DEVICE_NAME = /^(?:con|prn|aux|nul|com[1-9¹²³]|lpt[1-9¹²³]) *(?:\.|$)/iu

export function resolveWebpageFileName(customName: string, defaultFileName: string): string | null {
    const name = customName.trim()
    if (!name) return defaultFileName

    const stem = name.replace(/\.txt$/iu, '').trimEnd()
    if (!stem || /^\.+$/u.test(stem) || INVALID_FILE_NAME_CHARACTER.test(stem) || WINDOWS_DEVICE_NAME.test(stem)) {
        return null
    }

    const fileName = stem + '.txt'
    return new TextEncoder().encode(fileName).length <= MAX_FILE_NAME_BYTES ? fileName : null
}
