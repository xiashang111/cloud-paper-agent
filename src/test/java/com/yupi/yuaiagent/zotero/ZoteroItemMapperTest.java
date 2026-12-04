package com.yupi.yuaiagent.zotero;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yupi.yuaiagent.paper.PaperRecord;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Zotero Web API 条目映射：稳定键必须与离线导出脚本一致，否则增量 upsert 会产生重复文献。 */
class ZoteroItemMapperTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String ITEMS = """
            [
              {"key":"ABCD1234","version":42,"data":{
                "itemType":"journalArticle","title":"LoRA: Low-Rank Adaptation",
                "creators":[{"firstName":"Edward","lastName":"Hu","creatorType":"author"}],
                "date":"2021-10-06","DOI":"https://doi.org/10.48550/arXiv.2106.09685",
                "abstractNote":"We propose low-rank adaptation.",
                "publicationTitle":"ICLR",
                "tags":[{"tag":"PEFT"},{"tag":"LLM"}],
                "url":"https://example.org/paper","citationKey":"hu2021lora"}},
              {"key":"EFGH5678","version":43,"data":{"itemType":"attachment","title":"fulltext.pdf"}},
              {"key":"IJKL9012","version":44,"data":{
                "itemType":"preprint","title":"No DOI paper","date":"March 2024"}}
            ]
            """;

    @Test
    void 条目映射保留元数据并过滤附件笔记() throws Exception {
        List<PaperRecord> records = ZoteroItemMapper.mapItems(MAPPER.readTree(ITEMS));
        assertEquals(2, records.size(), "attachment 不是文献条目，必须过滤");

        PaperRecord first = records.get(0);
        assertEquals("10.48550/arXiv.2106.09685", first.getDoi());
        assertEquals("LoRA: Low-Rank Adaptation", first.getTitle());
        assertEquals(List.of("Edward Hu"), first.getAuthors());
        assertEquals(2021, first.getYear());
        assertEquals("ICLR", first.getVenue());
        assertEquals(List.of("PEFT", "LLM"), first.getTopics());
        assertEquals("ABCD1234", first.getZoteroKey());
        assertEquals("zotero-api", first.getSource());
        assertEquals("hu2021lora", first.getCitationKey());
        assertTrue(first.getModules().isEmpty(), "模块标签交给 PaperLibraryService 统一推断");
    }

    @Test
    void 无DOI时用zoteroKey构造稳定键() throws Exception {
        List<PaperRecord> records = ZoteroItemMapper.mapItems(MAPPER.readTree(ITEMS));
        PaperRecord noDoi = records.get(1);
        assertEquals("zotero:IJKL9012", noDoi.getDoi());
        assertEquals(2024, noDoi.getYear());
    }

    @Test
    void DOI清洗处理前缀与Markdown反引号尾标点() {
        assertEquals("10.1109/tpami.2021.3095381",
                ZoteroItemMapper.cleanDoi("10.1109/tpami.2021.3095381`."));
        assertEquals("10.1000/real", ZoteroItemMapper.cleanDoi("https://doi.org/10.1000/real"));
        assertEquals("10.1000/real", ZoteroItemMapper.cleanDoi("doi: 10.1000/real"));
        assertEquals("", ZoteroItemMapper.cleanDoi(null));
    }

    @Test
    void 删除清单能兼容不同版本的响应结构() throws Exception {
        JsonNode v3 = MAPPER.readTree("{\"items\":[\"ABCD1234\",\"EFGH5678\"],\"collections\":[]}");
        assertEquals(List.of("ABCD1234", "EFGH5678"),
                ZoteroItemMapper.extractDeletedKeys(v3));

        JsonNode nested = MAPPER.readTree("{\"deleted\":{\"items\":[\"IJKL9012\"]},\"version\":9}");
        assertTrue(ZoteroItemMapper.extractDeletedKeys(nested).contains("IJKL9012"));
        assertFalse(ZoteroItemMapper.extractDeletedKeys(nested).contains("9"));
    }

    @Test
    void 空输入与脏数据安全降级() throws Exception {
        assertTrue(ZoteroItemMapper.mapItems(null).isEmpty());
        assertTrue(ZoteroItemMapper.mapItems(MAPPER.readTree("{}")).isEmpty());
        assertEquals(0, ZoteroItemMapper.mapItems(MAPPER.readTree("""
                [{"key":"ABCD1234","data":{"itemType":"journalArticle","title":"  "}}]
                """)).size(), "无标题条目不能入库");
        assertNull(ZoteroItemMapper.yearOf("not a date"));
    }
}
