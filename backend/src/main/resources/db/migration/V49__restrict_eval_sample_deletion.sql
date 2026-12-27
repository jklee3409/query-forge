-- Deleting an evaluation sample used to delete the stored results of every past experiment that asked it.
-- Results and dataset membership now block the deletion. Deleting a run or a dataset still removes its own rows.

ALTER TABLE eval_dataset_item
    DROP CONSTRAINT eval_dataset_item_sample_id_fkey,
    ADD CONSTRAINT eval_dataset_item_sample_id_fkey
        FOREIGN KEY (sample_id) REFERENCES eval_samples (sample_id) ON DELETE RESTRICT;

ALTER TABLE rag_test_result_detail
    DROP CONSTRAINT rag_test_result_detail_sample_id_fkey,
    ADD CONSTRAINT rag_test_result_detail_sample_id_fkey
        FOREIGN KEY (sample_id) REFERENCES eval_samples (sample_id) ON DELETE RESTRICT;

ALTER TABLE rag_rewrite_anchor_eval
    DROP CONSTRAINT rag_rewrite_anchor_eval_sample_id_fkey,
    ADD CONSTRAINT rag_rewrite_anchor_eval_sample_id_fkey
        FOREIGN KEY (sample_id) REFERENCES eval_samples (sample_id) ON DELETE RESTRICT;

ALTER TABLE eval_judgments
    DROP CONSTRAINT eval_judgments_sample_id_fkey,
    ADD CONSTRAINT eval_judgments_sample_id_fkey
        FOREIGN KEY (sample_id) REFERENCES eval_samples (sample_id) ON DELETE RESTRICT;

ALTER TABLE retrieval_results
    DROP CONSTRAINT retrieval_results_eval_sample_id_fkey,
    ADD CONSTRAINT retrieval_results_eval_sample_id_fkey
        FOREIGN KEY (eval_sample_id) REFERENCES eval_samples (sample_id) ON DELETE RESTRICT;

ALTER TABLE rerank_results
    DROP CONSTRAINT rerank_results_eval_sample_id_fkey,
    ADD CONSTRAINT rerank_results_eval_sample_id_fkey
        FOREIGN KEY (eval_sample_id) REFERENCES eval_samples (sample_id) ON DELETE RESTRICT;
