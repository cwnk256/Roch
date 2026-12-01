package com.wuyunbin.rag.service.export;

import com.wuyunbin.rag.dto.ReportExportOptions;
import com.wuyunbin.rag.service.comparison.ComparisonResult;
import com.wuyunbin.rag.service.comparison.ComparisonGenerator;
import com.wuyunbin.rag.service.generation.model.Claim;
import com.wuyunbin.rag.service.generation.model.Evidence;
import com.wuyunbin.rag.service.generation.model.GeneratedDocument;
import com.wuyunbin.rag.service.generation.model.GeneratedSection;
import com.wuyunbin.rag.service.task.DocumentTaskProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.fontbox.ttf.CmapLookup;
import org.apache.fontbox.ttf.TTFParser;
import org.apache.fontbox.ttf.TrueTypeFont;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDBorderStyleDictionary;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageXYZDestination;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Component;

import java.awt.Color;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 基于 PDFBox 3.x 的 PDF 导出器。
 *
 * <p>PDF 依次呈现封面、摘要、可选目录、分章节正文和可选证据附录。</p>
 *
 * <p>中文字体通过 {@code rag.document-task.font-path} 从 classpath 或外部路径加载并嵌入，
 * 不硬编码操作系统字体目录；字体字节只加载一次并缓存，PDFBox 保存时自动子集化，
 * 最终 PDF 仅包含实际使用到的字形。字体缺失将直接失败（任务 FAILED），绝不退回无中文
 * glyph 的标准字体导致乱码。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PdfExporter implements DocumentExporter {

    private static final String PDF_SUFFIX = ".pdf";
    private static final DateTimeFormatter FILE_TS = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final DateTimeFormatter COVER_TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private static final Pattern HEADING = Pattern.compile("^#{1,6}\\s+(.*)$");
    private static final Pattern UNORDERED = Pattern.compile("^\\s*[-*+]\\s+(.*)$");
    private static final Pattern ORDERED = Pattern.compile("^\\s*(\\d+)[.、)]\\s+(.*)$");
    private static final Pattern HR = Pattern.compile("^\\s*[-*_]{3,}\\s*$");

    private final DocumentTaskProperties properties;
    private final ResourceLoader resourceLoader;

    /**
     * 字体字节缓存（绑定到具体 PDDocument 的 PDType0Font 每次导出新建，但字节只读取一次）。
     */
    private volatile byte[] fontBytesCache;

    /**
     * 落盘文件名主干：只放行安全字符，杜绝路径穿越；fileStem 实际为任务 ID。
     */
    static String sanitizeFileStem(String stem) {
        if (stem == null) {
            return "task";
        }
        String cleaned = stem.replaceAll("[^A-Za-z0-9_-]", "");
        return cleaned.isEmpty() ? "task" : cleaned;
    }

    // ============================== 字体 ==============================

    /**
     * 用户可读文件名：移除 Windows/Unix 非法文件名字符，防止穿越；为空时用类型+时间戳兜底。
     */
    static String sanitizeDisplayName(String title) {
        if (title == null) {
            return "DOCUMENT-" + LocalDateTime.now().format(FILE_TS);
        }
        String cleaned = title.replaceAll("[\\\\/:*?\"<>|\\r\\n\\t]", "").trim();
        cleaned = cleaned.replaceAll("\\s+", " ");
        if (cleaned.isBlank()) {
            return "DOCUMENT-" + LocalDateTime.now().format(FILE_TS);
        }
        return cleaned.length() > 80 ? cleaned.substring(0, 80).trim() : cleaned;
    }

    // ============================== 文件名处理 ==============================

    @Override
    public ExportedFile export(GeneratedDocument document, String fileStem, ReportExportOptions overrides) {
        return export(document, fileStem, overrides, Paths.get(properties.getOutputDir()));
    }

    @Override
    public ExportedFile export(GeneratedDocument document, String fileStem, ReportExportOptions overrides, Path outputRoot) {
        if (document == null) {
            throw new IllegalArgumentException("待导出文档不能为空");
        }
        String safeStem = sanitizeFileStem(fileStem);
        Path outputDir = outputRoot.resolve(safeStem);
        try {
            Files.createDirectories(outputDir);
        } catch (IOException e) {
            throw new IllegalStateException("创建 PDF 输出目录失败: " + outputDir, e);
        }
        Path output = outputDir.resolve(safeStem + PDF_SUFFIX);

        ReportExportOptions options = ReportExportOptions.merge(
                document.configuration() == null ? null : document.configuration().exportOptions(), overrides);
        try (PDDocument pdf = new PDDocument();
             TrueTypeFont ttf = new TTFParser().parseEmbedded(new ByteArrayInputStream(loadFontBytes()))) {
            PDType0Font font = PDType0Font.load(pdf, ttf, true);
            Layout layout = new Layout(pdf, font, ttf.getUnicodeCmapLookup(), document, options);
            layout.writeCover(document);
            layout.writeSummary(document);
            if (options.includeToc()) layout.writeTableOfContents(document);
            layout.writeSections(document);
            layout.writeClaimDetails();
            if (options.includeEvidenceAppendix()) layout.writeReferences(document);
            layout.close();
            pdf.getDocumentCatalog().setDocumentOutline(layout.outline());
            pdf.save(output.toFile());
        } catch (IOException e) {
            throw new IllegalStateException("PDF 生成失败: " + output, e);
        }

        String displayName = sanitizeDisplayName(document.title()) + PDF_SUFFIX;
        log.info("PDF 已生成 path={} displayName={} sections={} references={}",
                output, displayName, document.sections().size(), document.references().size());
        return new ExportedFile(displayName, output, "application/pdf", options);
    }

    private byte[] loadFontBytes() throws IOException {
        byte[] cached = fontBytesCache;
        if (cached != null) {
            return cached;
        }
        synchronized (this) {
            if (fontBytesCache == null) {
                String location = properties.getFontPath();
                Resource resource = resourceLoader.getResource(location);
                if (!resource.exists()) {
                    throw new IOException("中文字体资源不存在: " + location
                            + "（请配置 rag.document-task.font-path 指向包含中文 glyph 的 TTF 字体）");
                }
                try (InputStream in = resource.getInputStream()) {
                    fontBytesCache = in.readAllBytes();
                }
                log.info("已加载 PDF 中文字体: {} ({} bytes)", location, fontBytesCache.length);
            }
            return fontBytesCache;
        }
    }

    // ============================== PDF 排版游标 ==============================

    /**
     * 内部排版器：维护 A4 页面、中文字体与当前 y 坐标，自动分页与按宽度换行。
     * 每行使用独立 BT/ET 文本块，从而以页面绝对坐标定位，简化分页控制。
     */
    private final class Layout {

        private static final float PAGE_WIDTH = PDRectangle.A4.getWidth();
        private static final float PAGE_HEIGHT = PDRectangle.A4.getHeight();
        private static final float MARGIN_LEFT = 56f;
        private static final float MARGIN_RIGHT = 56f;
        private static final float MARGIN_TOP = 64f;
        private static final float MARGIN_BOTTOM = 60f;
        private static final float USABLE_WIDTH = PAGE_WIDTH - MARGIN_LEFT - MARGIN_RIGHT;

        private static final float COVER_TITLE_SIZE = 22f;
        private static final float BLOCK_TITLE_SIZE = 16f;
        private static final float SECTION_TITLE_SIZE = 13.5f;
        private static final float BODY_SIZE = 10.5f;
        private static final float BODY_LINE_HEIGHT = BODY_SIZE * 1.55f;
        private static final float SMALL_SIZE = 9f;
        private static final float SUPPORT_SIZE = 8.5f;
        private static final float SMALL_LINE_HEIGHT = SMALL_SIZE * 1.55f;
        private static final float SUPPORT_LINE_HEIGHT = SUPPORT_SIZE * 1.55f;
        private static final float CITATION_AND_SUPPORT_HEIGHT = SMALL_LINE_HEIGHT + SUPPORT_LINE_HEIGHT;
        private static final float CITATION_LEFT = MARGIN_LEFT + 14f;
        private static final float CITATION_WIDTH = PAGE_WIDTH - MARGIN_RIGHT - CITATION_LEFT;
        private static final float INLINE_LINK_GAP = 8f;
        private static final String CLAIM_DETAILS_TITLE = "结论核验详情";
        private static final String DETAILS_LINK = "查看详情";
        private static final String RETURN_LINK = "返回正文";
        private static final Color LINK_COLOR = new Color(28, 65, 109);
        private static final Color SUPPORT_COLOR = new Color(82, 82, 82);

        private final PDDocument pdf;
        private final PDType0Font font;
        private final CmapLookup unicodeCmap;
        private final PDDocumentOutline outline = new PDDocumentOutline();

        private final ReportExportOptions options;
        private final boolean historical;
        private final boolean linkCitations;
        private final Map<String, Evidence> byEvidenceId = new LinkedHashMap<>();
        private final Map<String, Integer> numbers = new LinkedHashMap<>();
        private final Map<String, Claim> byClaimId = new LinkedHashMap<>();
        private final Map<String, List<PDAnnotationLink>> linksByEvidenceId = new LinkedHashMap<>();
        private final List<ClaimDetail> claimDetails = new ArrayList<>();

        private record ClaimDetail(Claim claim, PDAnnotationLink link, PDPageXYZDestination bodyPosition) {}

        private PDPage page;
        private PDPageContentStream cs;
        private float y;

        private Layout(PDDocument pdf, PDType0Font font, CmapLookup unicodeCmap,
                       GeneratedDocument document, ReportExportOptions options) throws IOException {
            this.options = options;
            this.historical = "v1".equals(document.schemaVersion());
            this.linkCitations = !historical && options.includeEvidenceAppendix();
            for (Evidence evidence : document.evidenceSnapshots()) {
                byEvidenceId.put(evidence.evidenceId(), evidence);
                numbers.put(evidence.evidenceId(), numbers.size() + 1);
            }
            document.sections().forEach(section -> section.claims().forEach(claim -> byClaimId.put(claim.claimId(), claim)));
            document.summaryClaims().forEach(claim -> byClaimId.put(claim.claimId(), claim));
            this.pdf = pdf;
            this.font = font;
            this.unicodeCmap = unicodeCmap;
            newPage();
        }

        private static String stripInline(String text) {
            return text
                    .replace("**", "")
                    .replace("__", "")
                    .replace("`", "");
        }

        private void newPage() throws IOException {
            if (cs != null) {
                cs.close();
            }
            page = new PDPage(PDRectangle.A4);
            pdf.addPage(page);
            cs = new PDPageContentStream(pdf, page);
            y = PAGE_HEIGHT - MARGIN_TOP;
        }

        private void close() throws IOException {
            cs.close();
        }

        private PDDocumentOutline outline() {
            outline.openNode();
            return outline;
        }

        /**
         * 当前页剩余高度不足以容纳一行时翻页。
         */
        private void ensureSpace(float lineHeight) throws IOException {
            if (y - lineHeight < MARGIN_BOTTOM) {
                newPage();
            }
        }

        private void verticalGap(float gap) throws IOException {
            y -= gap;
            ensureSpace(0);
        }

        /**
         * 以绝对坐标绘制一行（独立 BT/ET）。
         */
        private void drawLine(String text, float fontSize, float x) throws IOException {
            float lineHeight = fontSize * 1.55f;
            ensureSpace(lineHeight);
            drawText(text, fontSize, x);
            y -= lineHeight;
        }

        private void drawText(String text, float fontSize, float x) throws IOException {
            cs.beginText();
            cs.setFont(font, fontSize);
            cs.newLineAtOffset(x, y);
            cs.showText(filterGlyphs(text));
            cs.endText();
        }

        /**
         * 单行水平居中。
         */
        private void drawLineCentered(String text, float fontSize) throws IOException {
            float width = textWidth(text, fontSize);
            float x = MARGIN_LEFT + Math.max(0f, (USABLE_WIDTH - width) / 2f);
            drawLine(text, fontSize, x);
        }

        /**
         * 按可用宽度把文本折成多行（逐 code point，支持中英文混排，长英文词在边界断开）。
         */
        private List<String> wrap(String text, float fontSize, float maxWidth) throws IOException {
            List<String> lines = new ArrayList<>();
            StringBuilder current = new StringBuilder();
            float currentWidth = 0f;
            for (int i = 0; i < text.length(); ) {
                int cp = text.codePointAt(i);
                i += Character.charCount(cp);
                if (cp == '\n') {
                    lines.add(current.toString());
                    current.setLength(0);
                    currentWidth = 0f;
                    continue;
                }
                String ch = new String(Character.toChars(cp));
                float w = textWidth(ch, fontSize);
                if (currentWidth + w > maxWidth && current.length() > 0) {
                    lines.add(current.toString());
                    current.setLength(0);
                    currentWidth = 0f;
                    if (cp == ' ') {
                        continue; // 行首不留空格
                    }
                }
                current.append(ch);
                currentWidth += w;
            }
            lines.add(current.toString());
            return lines;
        }

        /**
         * 绘制普通段落（自动换行，左边界 x）。
         */
        private void drawParagraph(String text, float fontSize, float x) throws IOException {
            drawParagraph(text, fontSize, x, 0f);
        }

        private void drawParagraph(String text, float fontSize, float x, float keepWithNext) throws IOException {
            float maxWidth = PAGE_WIDTH - MARGIN_RIGHT - x;
            List<String> lines = wrap(text, fontSize, maxWidth);
            for (int index = 0; index < lines.size(); index++) {
                if (keepWithNext > 0f && index == lines.size() - 1) {
                    ensureSpace(fontSize * 1.55f + keepWithNext);
                }
                drawLine(lines.get(index), fontSize, x);
            }
        }

        private float textWidth(String text, float fontSize) throws IOException {
            return font.getStringWidth(filterGlyphs(text)) / 1000f * fontSize;
        }

        // ---------------------------- 区块 ----------------------------

        /**
         * 去掉字体不支持的字符，避免绘制出 .notdef 空 glyph。
         *
         * <p>注意不能用 {@code PDType0Font.hasGlyph(int)}：该接口的参数是 PDF 内容流字符码，
         * 在 PDFBox 保存前子集化阶段该码即 GID，并非 Unicode 码位；直接传中文码位（如 U+8BBE）
         * 会被误判为缺字。字形覆盖应查询底层 TTF 的 Unicode cmap。</p>
         */
        private String filterGlyphs(String text) {
            StringBuilder sb = new StringBuilder(text.length());
            for (int i = 0; i < text.length(); ) {
                int cp = text.codePointAt(i);
                int count = Character.charCount(cp);
                if (unicodeCmap.getGlyphId(cp) != 0) {
                    sb.appendCodePoint(cp);
                } else if (Character.isWhitespace(cp)) {
                    sb.append(' ');
                } else {
                    // Preserve the identity of characters outside the embedded font's coverage.
                    sb.append("[U+").append(Integer.toHexString(cp).toUpperCase(java.util.Locale.ROOT)).append(']');
                }
                i += count;
            }
            return sb.toString();
        }

        private void writeCover(GeneratedDocument doc) throws IOException {
            y = PAGE_HEIGHT / 2.4f;
            for (String line : wrap(doc.title(), COVER_TITLE_SIZE, USABLE_WIDTH)) {
                drawLineCentered(line, COVER_TITLE_SIZE);
            }
            y -= 18f;
            drawLineCentered("生成时间：" + LocalDateTime.now().format(COVER_TS), BODY_SIZE);
            newPage();
        }

        private void writeSummary(GeneratedDocument doc) throws IOException {
            drawBlockTitle("摘要");
            if (historical) {
                drawParagraph("历史报告，仅有章节来源", SMALL_SIZE, MARGIN_LEFT);
            } else if (doc.comparison() == null && (!doc.summaryClaimIds().isEmpty() || !doc.summaryClaims().isEmpty())) {
                Set<String> ids = new LinkedHashSet<>(doc.summaryClaimIds());
                doc.summaryClaims().forEach(claim -> ids.add(claim.claimId()));
                for (String id : ids) writeClaim(byClaimId.get(id));
                verticalGap(14f);
                return;
            }
            String summary = doc.summary();
            if (summary == null || summary.isBlank()) {
                drawParagraph("（无摘要）", BODY_SIZE, MARGIN_LEFT);
            } else {
                drawRichText(summary);
            }
            if (doc.comparison() != null) {
                for (String id : doc.summaryClaimIds()) writeClaim(byClaimId.get(id));
            }
            verticalGap(14f);
        }

        private void writeTableOfContents(GeneratedDocument doc) throws IOException {
            drawBlockTitle("目录");
            int index = 1;
            for (GeneratedSection section : doc.sections()) {
                drawParagraph(index + ". " + section.title(), BODY_SIZE, MARGIN_LEFT);
                index++;
            }
            if (options.includeEvidenceAppendix()) drawParagraph(index + ". " + appendixTitle(), BODY_SIZE, MARGIN_LEFT);
            verticalGap(14f);
        }

        private void writeSections(GeneratedDocument doc) throws IOException {
            int index = 1;
            for (GeneratedSection section : doc.sections()) {
                verticalGap(10f);
                String sectionTitle = index + ". " + section.title();
                ensureSpace(SECTION_TITLE_SIZE * 1.55f);
                addBookmark(sectionTitle, page);
                drawParagraph(sectionTitle, SECTION_TITLE_SIZE, MARGIN_LEFT);
                verticalGap(4f);
                if (doc.comparison() != null && doc.configuration() != null
                        && index <= doc.configuration().sections().size()) {
                    writeComparisonSection(doc.comparison(), doc.configuration().sections().get(index - 1).sectionId());
                } else if (!historical && !section.claims().isEmpty()) {
                    for (Claim claim : section.claims()) writeClaim(claim);
                } else if (section.content() == null || section.content().isBlank()) {
                    drawParagraph("（本章节无内容）", BODY_SIZE, MARGIN_LEFT);
                } else {
                    drawRichText(section.content());
                }
                if (historical) writeSectionSources(section);
                index++;
            }
        }

        private void writeComparisonSection(ComparisonResult comparison, String sectionId) throws IOException {
            if ("matrix".equals(sectionId)) {
                Map<String, String> fileNames = new LinkedHashMap<>();
                comparison.documents().forEach(source -> fileNames.put(source.documentId(), source.fileName()));
                for (var row : comparison.rows()) {
                    drawParagraph(row.dimension(), SECTION_TITLE_SIZE, MARGIN_LEFT);
                    for (var cell : row.cells()) {
                        String status = switch (cell.status()) {
                            case FOUND -> "已取证";
                            case NOT_FOUND -> "本次未找到依据";
                            case RETRIEVAL_FAILED -> "检索失败";
                            case EXTRACTION_FAILED -> "提取失败";
                            case UNVERIFIED -> "无法核验";
                        };
                        drawParagraph(fileNames.getOrDefault(cell.documentId(), cell.documentId()) + " · " + status,
                                BODY_SIZE, MARGIN_LEFT);
                        if (cell.reason() != null && !cell.reason().isBlank())
                            drawParagraph(cell.reason(), SMALL_SIZE, MARGIN_LEFT);
                        for (var fact : cell.facts()) {
                            if (!fact.verified()) drawParagraph("比较字段未核验", SMALL_SIZE, MARGIN_LEFT);
                            List<String> values = new ArrayList<>();
                            addField(values, "对象", fact.object());
                            addField(values, "期间", fact.period());
                            addField(values, "条件", fact.condition());
                            addField(values, "指标", fact.metric());
                            addField(values, "原值", valueWithUnit(fact.rawValue(), fact.unit()));
                            addField(values, "换算值", valueWithUnit(fact.normalizedValue(), fact.normalizedUnit()));
                            if (!values.isEmpty()) drawParagraph(String.join(" · ", values), SMALL_SIZE, MARGIN_LEFT);
                            writeClaim(byClaimId.get(fact.claimId()));
                        }
                    }
                }
                return;
            }
            boolean found = false;
            for (var conclusion : comparison.conclusions()) {
                if (sectionId.equals(ComparisonGenerator.sectionId(conclusion.kind()))) {
                    found = true;
                    writeConclusion(conclusion);
                }
            }
            if (!found) drawParagraph("本次未找到可列入本节的比较结论。", BODY_SIZE, MARGIN_LEFT);
        }

        private void writeConclusion(ComparisonResult.Conclusion conclusion) throws IOException {
            drawParagraph(conclusion.text(), BODY_SIZE, MARGIN_LEFT);
            for (String claimId : conclusion.claimIds()) writeClaim(byClaimId.get(claimId));
        }

        private static String valueWithUnit(String value, String unit) {
            if (value == null || value.isBlank()) return null;
            return unit == null || unit.isBlank() ? value : value + " " + unit;
        }

        private static void addField(List<String> fields, String name, String value) {
            if (value != null && !value.isBlank()) fields.add(name + "：" + value);
        }

        private String appendixTitle() {
            return historical ? "参考资料" : "证据附录";
        }

        private String location(Evidence evidence) {
            List<String> parts = new ArrayList<>();
            parts.add(evidence.fileName() == null ? evidence.documentId() : evidence.fileName());
            if (evidence.pageStart() != null) {
                String pages = evidence.pageStart().toString();
                if (evidence.pageEnd() != null && !evidence.pageEnd().equals(evidence.pageStart()))
                    pages += "–" + evidence.pageEnd();
                parts.add("第 " + pages + " 页");
            }
            if (evidence.section() != null && !evidence.section().isBlank()) parts.add(evidence.section());
            if (evidence.nativeLocation() != null && !evidence.nativeLocation().isBlank()
                    && !evidence.nativeLocation().equals(evidence.section())) parts.add(evidence.nativeLocation());
            if (parts.size() == 1 && evidence.chunkIndex() != null) parts.add("切片 " + (evidence.chunkIndex() + 1));
            if (parts.size() == 1) parts.add("位置未记录");
            return String.join(" · ", parts);
        }

        private String citation(Evidence evidence) {
            String number = citationNumber(evidence.evidenceId());
            String location = location(evidence);
            return options.citationStyle() == ReportExportOptions.CitationStyle.FILE_LOCATION
                    ? "[" + location + "] " + number : number + " " + location;
        }

        private String citationNumber(String evidenceId) {
            return "[" + numbers.get(evidenceId) + "]";
        }

        private String sourceStatus(Evidence evidence) {
            if (evidence.sourceStatus() == null) return "来源未核验";
            return switch (evidence.sourceStatus()) {
                case MATCHED -> "原文已匹配";
                case SOURCE_UNAVAILABLE -> "来源不可用";
                case QUOTE_MISMATCH -> "引文不匹配";
            };
        }

        private void writeClaim(Claim claim) throws IOException {
            String text = claim == null ? "" : claim.text().stripTrailing();
            List<String> lines = wrap(text, BODY_SIZE, USABLE_WIDTH);
            for (String line : lines.subList(0, lines.size() - 1)) {
                drawLine(line, BODY_SIZE, MARGIN_LEFT);
            }

            String lastLine = lines.getLast();
            float linkWidth = textWidth(DETAILS_LINK, SMALL_SIZE);
            float linkX = lastLine.isEmpty() ? MARGIN_LEFT
                    : MARGIN_LEFT + textWidth(lastLine, BODY_SIZE) + INLINE_LINK_GAP;
            boolean fitsInline = linkX + linkWidth <= PAGE_WIDTH - MARGIN_RIGHT;
            ensureSpace(fitsInline ? BODY_LINE_HEIGHT : BODY_LINE_HEIGHT + SMALL_LINE_HEIGHT);
            PDPageXYZDestination bodyPosition = destinationAt(y + BODY_SIZE);
            if (!lastLine.isEmpty()) drawText(lastLine, BODY_SIZE, MARGIN_LEFT);
            if (!fitsInline) {
                y -= BODY_LINE_HEIGHT;
                linkX = CITATION_LEFT;
            }
            claimDetails.add(new ClaimDetail(claim, drawLink(DETAILS_LINK, linkX, linkWidth), bodyPosition));
            y -= (fitsInline ? BODY_LINE_HEIGHT : SMALL_LINE_HEIGHT) + 4f;
        }

        private void writeClaimDetails() throws IOException {
            if (claimDetails.isEmpty()) return;
            newPage();
            addBookmark(CLAIM_DETAILS_TITLE, page);
            drawBlockTitle(CLAIM_DETAILS_TITLE);

            float returnWidth = textWidth(RETURN_LINK, SMALL_SIZE);
            float headingX = MARGIN_LEFT + returnWidth + INLINE_LINK_GAP;
            float headingWidth = PAGE_WIDTH - MARGIN_RIGHT - headingX;
            for (ClaimDetail detail : claimDetails) {
                Claim claim = detail.claim();
                List<String> supportLines = wrap(supportNote(claim), SUPPORT_SIZE, CITATION_WIDTH);
                float openingHeight = BODY_LINE_HEIGHT + supportLines.size() * SUPPORT_LINE_HEIGHT + SMALL_LINE_HEIGHT;
                ensureSpace(openingHeight <= PAGE_HEIGHT - MARGIN_TOP - MARGIN_BOTTOM
                        ? openingHeight : BODY_LINE_HEIGHT + CITATION_AND_SUPPORT_HEIGHT);
                detail.link().setDestination(destinationAt(y + BODY_SIZE));
                drawLink(RETURN_LINK, MARGIN_LEFT, returnWidth).setDestination(detail.bodyPosition());
                drawText(detailHeading(claim, headingWidth), BODY_SIZE, headingX);
                y -= BODY_LINE_HEIGHT;
                drawSupportNote(supportLines);
                if (claim != null) writeClaimCitations(claim.evidenceIds());
                y -= 8f;
            }
        }

        private String detailHeading(Claim claim, float width) throws IOException {
            if (claim == null || claim.text().isBlank()) return "关联事实未记录";
            List<String> lines = wrap(claim.text().strip(), BODY_SIZE, width - textWidth("…", BODY_SIZE));
            return lines.getFirst() + (lines.size() > 1 ? "…" : "");
        }

        private String supportNote(Claim claim) {
            if (claim == null) {
                return "证据不足：未找到关联事实";
            }
            String status = switch (claim.supportStatus()) {
                case SUPPORTED -> "支持";
                case PARTIAL -> "部分支持";
                case CONFLICT -> "与原文冲突";
                case INSUFFICIENT -> "证据不足";
                case null -> "证据不足";
            };
            return (claim.automatic() ? "自动判断：" : "支持判断：") + status
                    + (claim.reason() == null ? "" : " · " + claim.reason());
        }

        private void drawSupportNote(List<String> lines) throws IOException {
            for (String line : lines) {
                ensureSpace(SUPPORT_LINE_HEIGHT);
                cs.saveGraphicsState();
                cs.setNonStrokingColor(SUPPORT_COLOR);
                drawText(line, SUPPORT_SIZE, CITATION_LEFT);
                cs.restoreGraphicsState();
                y -= SUPPORT_LINE_HEIGHT;
            }
        }

        private void writeClaimCitations(List<String> evidenceIds) throws IOException {
            if (evidenceIds.isEmpty()) {
                drawLine("无引用", SMALL_SIZE, CITATION_LEFT);
                return;
            }
            if (linkCitations && options.citationStyle() == ReportExportOptions.CitationStyle.NUMBERED) {
                writeNumberedCitations(evidenceIds);
                return;
            }
            for (String evidenceId : evidenceIds) {
                Evidence evidence = byEvidenceId.get(evidenceId);
                if (evidence == null) {
                    drawLine("来源不可用", SMALL_SIZE, CITATION_LEFT);
                } else if (linkCitations) {
                    for (String line : wrap(citation(evidence), SMALL_SIZE, CITATION_WIDTH)) {
                        ensureSpace(SMALL_LINE_HEIGHT);
                        drawLinkedCitation(evidenceId, line, CITATION_LEFT, textWidth(line, SMALL_SIZE));
                        y -= SMALL_LINE_HEIGHT;
                    }
                } else {
                    drawParagraph(citation(evidence) + " " + sourceStatus(evidence), SMALL_SIZE, CITATION_LEFT);
                }
            }
        }

        private void writeNumberedCitations(List<String> evidenceIds) throws IOException {
            ensureSpace(SMALL_LINE_HEIGHT);
            String prefix = "引用 ";
            drawText(prefix, SMALL_SIZE, CITATION_LEFT);
            float x = CITATION_LEFT + textWidth(prefix, SMALL_SIZE);
            float spaceWidth = textWidth(" ", SMALL_SIZE);
            for (String evidenceId : evidenceIds) {
                boolean available = byEvidenceId.containsKey(evidenceId);
                String label = available ? citationNumber(evidenceId) : "来源不可用";
                float width = textWidth(label, SMALL_SIZE);
                if (x + width > PAGE_WIDTH - MARGIN_RIGHT) {
                    y -= SMALL_LINE_HEIGHT;
                    ensureSpace(SMALL_LINE_HEIGHT);
                    x = CITATION_LEFT;
                }
                if (available) {
                    drawLinkedCitation(evidenceId, label, x, width);
                } else {
                    drawText(label, SMALL_SIZE, x);
                }
                x += width + spaceWidth;
            }
            y -= SMALL_LINE_HEIGHT;
        }

        private void drawLinkedCitation(String evidenceId, String label, float x, float width) throws IOException {
            if (width <= 0f) return;
            PDAnnotationLink link = drawLink(label, x, width);
            linksByEvidenceId.computeIfAbsent(evidenceId, ignored -> new ArrayList<>()).add(link);
        }

        private PDAnnotationLink drawLink(String label, float x, float width) throws IOException {
            cs.saveGraphicsState();
            cs.setNonStrokingColor(LINK_COLOR);
            drawText(label, SMALL_SIZE, x);
            cs.setStrokingColor(LINK_COLOR);
            cs.setLineWidth(0.5f);
            cs.moveTo(x, y - 1.5f);
            cs.lineTo(x + width, y - 1.5f);
            cs.stroke();
            cs.restoreGraphicsState();

            PDAnnotationLink link = new PDAnnotationLink();
            link.setContents(label);
            link.setRectangle(new PDRectangle(x, y - 2f, width, SMALL_SIZE + 2f));
            PDBorderStyleDictionary border = new PDBorderStyleDictionary();
            border.setWidth(0f);
            link.setBorderStyle(border);
            page.getAnnotations().add(link);
            return link;
        }

        private void bindEvidenceLinks(String evidenceId) {
            List<PDAnnotationLink> links = linksByEvidenceId.get(evidenceId);
            if (links == null) return;
            PDPageXYZDestination destination = destinationAt(y + BODY_SIZE);
            links.forEach(link -> link.setDestination(destination));
        }

        private PDPageXYZDestination destinationAt(float top) {
            PDPageXYZDestination destination = new PDPageXYZDestination();
            destination.setPage(page);
            destination.setLeft((int) MARGIN_LEFT - 8);
            destination.setTop((int) Math.ceil(top));
            return destination;
        }

        private void addBookmark(String title, PDPage targetPage) {
            PDOutlineItem bookmark = new PDOutlineItem();
            bookmark.setTitle(title);
            PDPageXYZDestination destination = new PDPageXYZDestination();
            destination.setPage(targetPage);
            destination.setTop((int) Math.ceil(y + SECTION_TITLE_SIZE));
            bookmark.setDestination(destination);
            outline.addLast(bookmark);
        }

        /**
         * 章节末尾以小字列出本章节引用的文件名（去重，不伪造页码）。
         */
        private void writeSectionSources(GeneratedSection section) throws IOException {
            if (section.evidences() == null || section.evidences().isEmpty()) {
                return;
            }
            Set<String> names = new LinkedHashSet<>();
            for (Evidence evidence : section.evidences()) {
                String name = options.citationStyle() == ReportExportOptions.CitationStyle.FILE_LOCATION
                        ? location(evidence) : evidence.fileName();
                if (name != null && !name.isBlank()) names.add(name);
            }
            if (names.isEmpty()) {
                return;
            }
            verticalGap(3f);
            drawParagraph("来源：" + String.join("；", names), SMALL_SIZE, MARGIN_LEFT);
            verticalGap(4f);
        }

        private void writeReferences(GeneratedDocument doc) throws IOException {
            newPage();
            drawBlockTitle(appendixTitle());
            if (!historical) {
                if (byEvidenceId.isEmpty()) drawParagraph("没有证据快照", BODY_SIZE, MARGIN_LEFT);
                for (Evidence evidence : byEvidenceId.values()) {
                    boolean hasQuote = evidence.quote() != null && !evidence.quote().isBlank();
                    boolean hasAttemptedQuote = evidence.attemptedQuote() != null && !evidence.attemptedQuote().isBlank();
                    float firstExcerptHeight = hasQuote ? BODY_SIZE * 1.55f : hasAttemptedQuote ? SMALL_LINE_HEIGHT : 0f;
                    ensureSpace(BODY_SIZE * 1.55f + firstExcerptHeight);
                    bindEvidenceLinks(evidence.evidenceId());
                    drawParagraph(citation(evidence) + " · " + sourceStatus(evidence),
                            BODY_SIZE, MARGIN_LEFT, firstExcerptHeight);
                    if (hasQuote)
                        drawParagraph("原文摘录：" + evidence.quote(), BODY_SIZE, MARGIN_LEFT);
                    if (hasAttemptedQuote)
                        drawParagraph("待核引文：" + evidence.attemptedQuote(), SMALL_SIZE, MARGIN_LEFT);
                    y -= 5f;
                }
                return;
            }
            List<Evidence> references = doc.references();
            if (references.isEmpty()) {
                drawParagraph("（本文档未引用外部资料）", BODY_SIZE, MARGIN_LEFT);
                return;
            }
            int index = 1;
            for (Evidence evidence : references) {
                String name = evidence.fileName() == null ? evidence.documentId() : evidence.fileName();
                StringBuilder line = new StringBuilder("[").append(index++).append("] ").append(name);
                // 页码仅在存在时追加；当前 Phase 1 不写入页码，保持不补造
                if (evidence.pageStart() != null) {
                    line.append("，第 ").append(evidence.pageStart());
                    if (evidence.pageEnd() != null && !evidence.pageEnd().equals(evidence.pageStart())) {
                        line.append('-').append(evidence.pageEnd());
                    }
                    line.append(" 页");
                }
                drawParagraph(line.toString(), BODY_SIZE, MARGIN_LEFT);
            }
        }

        private void drawBlockTitle(String title) throws IOException {
            drawLine(title, BLOCK_TITLE_SIZE, MARGIN_LEFT);
            verticalGap(6f);
        }

        /**
         * 轻量 Markdown 渲染：支持 # 标题、- / 1. 列表、空行分段，并剥离星号与反引号等行内标记；
         * 表格行与水平线按普通文本或跳过处理（第一版不实现复杂表格排版）。
         */
        private void drawRichText(String markdown) throws IOException {
            String[] rawLines = markdown.replace("\r\n", "\n").split("\n", -1);
            for (String raw : rawLines) {
                String line = raw.strip();

                if (line.isEmpty()) {
                    verticalGap(6f);
                    continue;
                }
                if (HR.matcher(line).matches()) {
                    continue;
                }

                Matcher heading = HEADING.matcher(line);
                if (heading.matches()) {
                    verticalGap(4f);
                    drawParagraph(stripInline(heading.group(1)), SECTION_TITLE_SIZE, MARGIN_LEFT);
                    verticalGap(2f);
                    continue;
                }

                Matcher unordered = UNORDERED.matcher(line);
                if (unordered.matches()) {
                    drawListItem("• ", stripInline(unordered.group(1)));
                    continue;
                }

                Matcher ordered = ORDERED.matcher(line);
                if (ordered.matches()) {
                    drawListItem(ordered.group(1) + ". ", stripInline(ordered.group(2)));
                    continue;
                }

                drawParagraph(stripInline(line), BODY_SIZE, MARGIN_LEFT);
            }
        }

        /**
         * 列表项：首行带前缀，续行悬挂缩进对齐。
         */
        private void drawListItem(String prefix, String text) throws IOException {
            float indent = MARGIN_LEFT + 16f;
            List<String> wrapped = wrap(text, BODY_SIZE, PAGE_WIDTH - MARGIN_RIGHT - indent);
            if (wrapped.isEmpty()) {
                drawLine(prefix, BODY_SIZE, MARGIN_LEFT);
                return;
            }
            drawLine(prefix + wrapped.get(0), BODY_SIZE, MARGIN_LEFT);
            for (int i = 1; i < wrapped.size(); i++) {
                drawLine(wrapped.get(i), BODY_SIZE, indent);
            }
        }
    }
}
