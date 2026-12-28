-- ============================================================================
-- 阶段六性能优化：qa_record 关键词检索改用 ngram 全文索引
--   优化前：WHERE (q.question LIKE '%kw%' OR q.answer LIKE '%kw%')
--           → 前导通配符无法走索引，EXPLAIN type=ALL 全表扫描
--   优化后：FULLTEXT (question, answer) WITH PARSER ngram
--           + MATCH(q.question, q.answer) AGAINST (? IN NATURAL LANGUAGE MODE)
-- 说明：本脚本为增量迁移，只加索引、不动数据；可重复执行前先查
--       information_schema.statistics 里是否已存在 ft_qa_content。
-- ============================================================================
ALTER TABLE `qa_record`
    ADD FULLTEXT KEY `ft_qa_content` (`question`, `answer`) WITH PARSER ngram;
