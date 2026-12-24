# PdfBox-Android decodes JPEG 2000 images through an optional library it doesn't depend on.
# Without it those images are skipped, which costs text extraction nothing; tell R8 it is missing
# on purpose.
-dontwarn com.gemalto.jp2.**
