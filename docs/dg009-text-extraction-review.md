# DG-009 native PDF text extraction

The owner approved M02 and the M03 kickoff on 17 December 2026. [DG-008 merge](https://github.com/SalilHarit/DocGrid-private-history/pull/18) · [DG-009 ticket](https://github.com/SalilHarit/DocGrid-private-history/issues/19)

## Scope and behavior

DG-009 implements FR-005 and test T04. The dev endpoint resolves the authenticated owner's current version using the DG-008 ownership query. Once the original is authorized and its storage path checked, PDFBox reads the existing private file. The request returns the extracted text and outcome without creating another stored object.

The processor returns `EXTRACTED` when it finds usable native text. A scan made up of images returns `OCR_REQUIRED` with empty text. Blank and otherwise unreadable text layers can produce the same flag. A PDF with both native text and scanned pages can return the text present in the PDF. OCR and page-by-page OCR reporting are later work.

## Limits and failure paths

The dev profile caps extraction at 100 pages, 1 MiB of UTF-8 output, and a 30-second request deadline after extraction is submitted. The result is rejected when it exceeds a limit. Two workers run extraction with zero waiting slots. Saturation returns HTTP 503, while corrupt PDFs and policy limits return HTTP 422. Foreign document IDs return HTTP 404 before extraction starts.

The deadline cancels the worker cooperatively. If a parser call fails to respond to interruption, its worker remains occupied until it exits, which bounds the number of such calls. The local profile is for trusted or synthetic PDFs. External exposure requires the isolated parser process and enforced termination described in NFR-01.

## Verification

The PostgreSQL-backed HTTP tests use synthetic PDFs with a native text layer, image-only content, excess pages, excessive UTF-8 output, and a corrupt original. The tests check the owner and CSRF boundaries. Separate tests verify cancellation at the deadline and rejection when both workers are busy.

One local fixture run took 123 ms end to end for a one-page text PDF and 65 ms for a one-page image-only PDF. These timings include HTTP authentication and the ownership query. Each is a single observation on a synthetic fixture.

For the independent exercise, explain what outcome the current API returns for a PDF with a native-text cover page and ten scanned pages, and what a future page-level OCR feature would need to report.
