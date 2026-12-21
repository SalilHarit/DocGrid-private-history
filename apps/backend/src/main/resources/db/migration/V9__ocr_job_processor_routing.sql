-- OCR is a distinct job type with an explicit processor version.
-- Existing native jobs are not rewritten. Unexpected historical mappings fail migration.
ALTER TABLE docgrid.processing_job
    DROP CONSTRAINT processing_job_type_check,
    ADD CONSTRAINT processing_job_type_check
        CHECK (
            (type = 'EXTRACT_TEXT' AND processor_version = 'native-pdf-v1')
            OR (type = 'OCR_TEXT' AND processor_version = 'ocr-pdf-v1')
        );
