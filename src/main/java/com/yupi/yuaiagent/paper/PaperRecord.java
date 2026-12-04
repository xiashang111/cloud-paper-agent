package com.yupi.yuaiagent.paper;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

/**
 * 导入 / 检索统一使用的文献卡片。
 *
 * <p>字段刻意只保留元数据与摘要，不存 PDF 全文：
 * 云端方案不依赖本地文件路径，且避免把大段全文塞进 prompt。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class PaperRecord {

    /** DOI；无 DOI 时用 zotero:&lt;key&gt; 作为稳定键，保证幂等。 */
    private String doi;
    private String title;
    private List<String> authors = List.of();
    private Integer year;
    private String venue;
    private String abstractText;
    private List<String> modules = List.of();
    private List<String> topics = List.of();
    private String source = "zotero";
    private String zoteroKey;
    private String itemType;
    private String url;
    private String oaPdfUrl;
    private String citationKey;

    public PaperRecord() {
    }

    public String getDoi() {
        return doi;
    }

    public void setDoi(String doi) {
        this.doi = doi;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public List<String> getAuthors() {
        return authors;
    }

    public void setAuthors(List<String> authors) {
        this.authors = authors == null ? List.of() : authors;
    }

    public Integer getYear() {
        return year;
    }

    public void setYear(Integer year) {
        this.year = year;
    }

    public String getVenue() {
        return venue;
    }

    public void setVenue(String venue) {
        this.venue = venue;
    }

    public String getAbstractText() {
        return abstractText;
    }

    public void setAbstractText(String abstractText) {
        this.abstractText = abstractText;
    }

    public List<String> getModules() {
        return modules;
    }

    public void setModules(List<String> modules) {
        this.modules = modules == null ? List.of() : modules;
    }

    public List<String> getTopics() {
        return topics;
    }

    public void setTopics(List<String> topics) {
        this.topics = topics == null ? List.of() : topics;
    }

    public String getSource() {
        return source;
    }

    public void setSource(String source) {
        this.source = source;
    }

    public String getZoteroKey() {
        return zoteroKey;
    }

    public void setZoteroKey(String zoteroKey) {
        this.zoteroKey = zoteroKey;
    }

    public String getItemType() {
        return itemType;
    }

    public void setItemType(String itemType) {
        this.itemType = itemType;
    }

    public String getUrl() {
        return url;
    }

    public void setUrl(String url) {
        this.url = url;
    }

    public String getOaPdfUrl() {
        return oaPdfUrl;
    }

    public void setOaPdfUrl(String oaPdfUrl) {
        this.oaPdfUrl = oaPdfUrl;
    }

    public String getCitationKey() {
        return citationKey;
    }

    public void setCitationKey(String citationKey) {
        this.citationKey = citationKey;
    }
}
