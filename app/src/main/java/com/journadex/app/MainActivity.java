package com.journadex.app;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintManager;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

import org.json.JSONArray;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;

public class MainActivity extends AppCompatActivity {
    private WebView webView;
    private WebView printWebView;
    private ValueCallback<Uri[]> filePathCallback;

    private byte[] pendingSaveBytes;
    private String pendingSaveFilename;

    private final ActivityResultLauncher<Intent> fileChooserLauncher =
        registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
            if (filePathCallback == null) return;
            Uri[] results = null;
            if (result.getResultCode() == Activity.RESULT_OK && result.getData() != null) {
                Intent data = result.getData();
                if (data.getClipData() != null) {
                    int count = data.getClipData().getItemCount();
                    results = new Uri[count];
                    for (int i = 0; i < count; i++) {
                        results[i] = data.getClipData().getItemAt(i).getUri();
                    }
                } else if (data.getData() != null) {
                    results = new Uri[]{data.getData()};
                }
            }
            filePathCallback.onReceiveValue(results);
            filePathCallback = null;
        });

    private final ActivityResultLauncher<Intent> createDocumentLauncher =
        registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
            byte[] bytesToSave = pendingSaveBytes;
            String nameToShow = pendingSaveFilename;
            pendingSaveBytes = null;
            pendingSaveFilename = null;

            if (result.getResultCode() == Activity.RESULT_OK && result.getData() != null && result.getData().getData() != null && bytesToSave != null) {
                Uri destUri = result.getData().getData();
                new Thread(() -> {
                    try (OutputStream os = getContentResolver().openOutputStream(destUri)) {
                        if (os == null) throw new RuntimeException("Unable to open destination file");
                        os.write(bytesToSave);
                        os.flush();
                        runOnUiThread(() -> Toast.makeText(this, "Saved: " + nameToShow, Toast.LENGTH_LONG).show());
                    } catch (Exception e) {
                        runOnUiThread(() -> Toast.makeText(this, "Save failed: " + e.getMessage(), Toast.LENGTH_LONG).show());
                    }
                }).start();
            } else {
                Toast.makeText(this, "Save cancelled", Toast.LENGTH_SHORT).show();
            }
        });

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        webView = new WebView(this);
        setContentView(webView);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);

        webView.addJavascriptInterface(new AndroidBridge(), "AndroidBridge");
        webView.setWebViewClient(new WebViewClient());
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView vw, ValueCallback<Uri[]> cb, FileChooserParams params) {
                if (filePathCallback != null) filePathCallback.onReceiveValue(null);
                filePathCallback = cb;
                Intent intent = params.createIntent();
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                try {
                    fileChooserLauncher.launch(intent);
                } catch (Exception e) {
                    filePathCallback = null;
                    return false;
                }
                return true;
            }
        });

        webView.setDownloadListener((url, userAgent, contentDisposition, mimeType, contentLength) -> {
            String guessedName = URLUtil.guessFileName(url, contentDisposition, mimeType);
            String safeMime = (mimeType != null && !mimeType.isEmpty()) ? mimeType : "application/octet-stream";
            if (url != null && url.startsWith("blob:")) {
                String escapedUrl = url.replace("'", "\\'");
                String escapedName = guessedName.replace("'", "\\'");
                String escapedMime = safeMime.replace("'", "\\'");
                String js = "fetch('" + escapedUrl + "').then(r=>r.blob()).then(b=>{const fr=new FileReader();fr.onload=()=>{AndroidBridge.saveFile(fr.result,'" + escapedName + "','" + escapedMime + "');};fr.readAsDataURL(b);});";
                webView.evaluateJavascript(js, null);
            } else if (url != null && url.startsWith("data:")) {
                saveDataUrlWithPicker(url, guessedName, safeMime);
            }
        });

        webView.loadUrl("file:///android_asset/www/index.html");
    }

    private String sanitizeFilename(String name) {
        if (name == null || name.trim().isEmpty()) {
            return "journadex_file_" + System.currentTimeMillis();
        }
        return name.trim().replaceAll("[\\\\/:*?\"<>|]", "_");
    }

    private String extractMimeFromDataUrl(String header, String fallbackMime) {
        if (fallbackMime != null && !fallbackMime.trim().isEmpty() && !fallbackMime.equals("application/octet-stream")) {
            return fallbackMime.trim();
        }
        if (header != null && header.startsWith("data:")) {
            int semi = header.indexOf(';');
            int colon = header.indexOf(':');
            if (colon >= 0 && semi > colon + 1) {
                return header.substring(colon + 1, semi);
            }
        }
        return (fallbackMime != null && !fallbackMime.trim().isEmpty()) ? fallbackMime.trim() : "application/octet-stream";
    }

    private void saveDataUrlWithPicker(String dataUrl, String filename, String mimeType) {
        try {
            if (dataUrl == null || !dataUrl.contains(",")) {
                runOnUiThread(() -> Toast.makeText(this, "Save failed: invalid file data", Toast.LENGTH_SHORT).show());
                return;
            }
            String[] parts = dataUrl.split(",", 2);
            byte[] bytes = Base64.decode(parts[1], Base64.DEFAULT);
            String safeName = sanitizeFilename(filename);
            String resolvedMime = extractMimeFromDataUrl(parts[0], mimeType);

            runOnUiThread(() -> {
                pendingSaveBytes = bytes;
                pendingSaveFilename = safeName;

                Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType(resolvedMime);
                intent.putExtra(Intent.EXTRA_TITLE, safeName);
                try {
                    createDocumentLauncher.launch(intent);
                } catch (Exception e) {
                    pendingSaveBytes = null;
                    pendingSaveFilename = null;
                    Toast.makeText(this, "Could not open save picker: " + e.getMessage(), Toast.LENGTH_LONG).show();
                }
            });
        } catch (Exception e) {
            runOnUiThread(() -> Toast.makeText(this, "Save failed: " + e.getMessage(), Toast.LENGTH_LONG).show());
        }
    }

    public class AndroidBridge {
        @JavascriptInterface
        public void saveFile(String dataUrl, String filename, String mimeType) {
            saveDataUrlWithPicker(dataUrl, filename, mimeType);
        }

        @JavascriptInterface
        public void saveBase64File(String dataUrl, String baseName) {
            saveDataUrlWithPicker(dataUrl, baseName, "application/octet-stream");
        }

        @JavascriptInterface
        public String renderPdfPages(String dataUrl) {
            JSONArray pages = new JSONArray();
            File tmpPdf = null;
            try {
                if (dataUrl == null || !dataUrl.contains(",")) return "[]";
                String[] parts = dataUrl.split(",", 2);
                byte[] bytes = Base64.decode(parts[1], Base64.DEFAULT);
                tmpPdf = File.createTempFile("jdx_pdf_", ".pdf", getCacheDir());
                try (FileOutputStream fos = new FileOutputStream(tmpPdf)) {
                    fos.write(bytes);
                }
                try (ParcelFileDescriptor pfd = ParcelFileDescriptor.open(tmpPdf, ParcelFileDescriptor.MODE_READ_ONLY);
                     PdfRenderer renderer = new PdfRenderer(pfd)) {
                    int maxPages = Math.min(renderer.getPageCount(), 20);
                    for (int i = 0; i < maxPages; i++) {
                        try (PdfRenderer.Page page = renderer.openPage(i)) {
                            int targetWidth = 1000;
                            int targetHeight = Math.max(1, (int) ((float) page.getHeight() * targetWidth / Math.max(1, page.getWidth())));
                            Bitmap bmp = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888);
                            Canvas canvas = new Canvas(bmp);
                            canvas.drawColor(Color.WHITE);
                            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);

                            ByteArrayOutputStream baos = new ByteArrayOutputStream();
                            bmp.compress(Bitmap.CompressFormat.JPEG, 85, baos);
                            bmp.recycle();

                            String b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
                            pages.put("data:image/jpeg;base64," + b64);
                        }
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (tmpPdf != null && tmpPdf.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    tmpPdf.delete();
                }
            }
            return pages.toString();
        }

        @JavascriptInterface
        public void printHtml(String htmlContent, String jobName) {
            runOnUiThread(() -> {
                WebView pwv = new WebView(MainActivity.this);
                pwv.getSettings().setJavaScriptEnabled(false);
                pwv.setWebViewClient(new WebViewClient() {
                    @Override
                    public void onPageFinished(WebView view, String url) {
                        PrintManager printManager = (PrintManager) getSystemService(Context.PRINT_SERVICE);
                        if (printManager != null) {
                            String safeJob = (jobName != null && !jobName.trim().isEmpty()) ? jobName : "Journadex Report";
                            PrintDocumentAdapter adapter = view.createPrintDocumentAdapter(safeJob);
                            printManager.print(safeJob, adapter, new PrintAttributes.Builder().build());
                        }
                    }
                });
                printWebView = pwv;
                pwv.loadDataWithBaseURL(null, htmlContent, "text/html", "UTF-8", null);
            });
        }
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }
}
