package com.wuyunbin.rag.service.export;

import com.wuyunbin.rag.dto.ReportExportOptions;

import java.nio.file.Path;

/**
 * 导出结果文件及生成文件时实际使用的设置。
 */
public record ExportedFile(

        String fileName,

        Path path,

        String contentType,
        ReportExportOptions exportOptions
) {
}
