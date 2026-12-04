package com.yupi.yuaiagent.paper;

/**
 * 一篇 PDF 的一个页级文本块（离线 ETL 产物的一行）。
 *
 * <p>{@code doi} 是云端 papers 表的稳定键：有 DOI 用 DOI，无 DOI 用 {@code zotero:<key>}。
 * {@code page} 是 PDF 的 1-based 物理页码，{@code chunkIndex} 是页内分块序号，
 * 三者共同构成幂等键。
 */
public record PaperPageRecord(String doi, String title, Integer page,
                              Integer chunkIndex, String text) {
}
