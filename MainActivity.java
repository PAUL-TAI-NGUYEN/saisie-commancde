package fr.ngplus.commandes;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ContentValues;
import android.content.Intent;
import android.content.UriPermission;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.util.Xml;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Application de saisie vocale de commandes.
 * L'ecran est la page index.html (dossier assets), affichee dans une WebView.
 * Le code Java fournit a la page ce que la WebView ne sait pas faire seule :
 *  - la reconnaissance vocale (moteur Android, en francais)
 *  - la lecture de Article.xml et Client.xml, deposes sur le telephone dans
 *    Stockage interne > Documents > Android (voir la classe Catalogue). L'utilisateur
 *    designe ce dossier une seule fois ; aucune autorisation speciale n'est demandee.
 *  - la recherche d'article dans le catalogue
 *  - l'enregistrement du CSV dans Telechargements et son partage
 */
public class MainActivity extends Activity {

    private static final int REQ_MICRO = 2;
    private static final int REQ_DOSSIER = 3;
    private static final String REGLAGES = "reglages";
    private static final String CLE_DOSSIER = "dossierDonnees";
    // Dossier propose a l'ouverture du selecteur : Stockage interne > Documents > Android
    private static final String DOSSIER_PROPOSE =
            "content://com.android.externalstorage.documents/document/primary%3ADocuments%2FAndroid";
    private static final String FICHIER_ARTICLES = "Article.xml";
    private static final String FICHIER_CLIENTS = "Client.xml";
    private static final String CACHE_ARTICLES = "articles.cache";

    private WebView web;
    private SpeechRecognizer reco;
    private boolean ecouteEnAttente = false;

    // Donnees (articles et clients)
    private final Catalogue catalogue = new Catalogue();
    private boolean pagePrete = false;
    private boolean chargementEnCours = false;
    private boolean donneesChargees = false;
    private String signatureArticles = "";
    private String signatureClients = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        web = new WebView(this);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);       // localStorage : commandes validees
        s.setAllowFileAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);

        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient());   // necessaire pour les messages (alert)

        web.addJavascriptInterface(new Pont(), "AndroidVoix");
        web.loadUrl("file:///android_asset/index.html");

        // Demande l'acces au micro des le premier lancement (une seule fois)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MICRO);
        }

        // L'ancienne version memorisait les articles dans ce fichier : il ne sert plus
        new File(getFilesDir(), "articles.json").delete();
    }

    // Au retour dans l'application : relit les fichiers s'ils ont ete remplaces
    @Override
    protected void onResume() {
        super.onResume();
        verifierDonnees(false);
    }

    // ====== Pont entre la page et Android ======
    private class Pont {
        @JavascriptInterface
        public void ecouter() {
            runOnUiThread(MainActivity.this::demarrerEcoute);
        }

        @JavascriptInterface
        public void enregistrerCsv(String texte) {
            runOnUiThread(() -> sauverCsv(texte));
        }

        /** La page est affichee : on peut lui envoyer l'etat des donnees. */
        @JavascriptInterface
        public void pagePrete() {
            runOnUiThread(() -> {
                pagePrete = true;
                verifierDonnees(false);
            });
        }

        /** Bouton "Choisir le dossier des fichiers". */
        @JavascriptInterface
        public void autoriserFichiers() {
            runOnUiThread(MainActivity.this::choisirDossier);
        }

        /** Bouton "Relire les fichiers". */
        @JavascriptInterface
        public void relireFichiers() {
            runOnUiThread(() -> verifierDonnees(true));
        }

        /** Recherche d'article : retourne du JSON [{"c":code,"l":libelle,"s":score}]. */
        @JavascriptInterface
        public String chercherArticles(String phrase, int n) {
            try {
                return catalogue.chercherArticles(phrase, n);
            } catch (Throwable t) {
                return "[]";
            }
        }

        /** Liste des clients en JSON : [[code, nom, ville, code postal]]. */
        @JavascriptInterface
        public String lireClients() {
            try {
                return catalogue.clientsJson();
            } catch (Throwable t) {
                return "[]";
            }
        }
    }

    // ====== Donnees : Article.xml et Client.xml dans le dossier designe par l'utilisateur ======

    /** Un fichier du dossier des donnees. */
    private static final class Doc {
        final Uri uri;
        final long taille;
        final long modifie;

        Doc(Uri uri, long taille, long modifie) {
            this.uri = uri;
            this.taille = taille;
            this.modifie = modifie;
        }

        String signature() {
            return Catalogue.signature(taille, modifie);
        }
    }

    /** Dossier deja designe et toujours autorise, sinon null. */
    private Uri dossierDonnees() {
        String s = getSharedPreferences(REGLAGES, MODE_PRIVATE).getString(CLE_DOSSIER, "");
        if (s == null || s.isEmpty()) return null;
        Uri u = Uri.parse(s);
        for (UriPermission p : getContentResolver().getPersistedUriPermissions()) {
            if (p.isReadPermission() && u.equals(p.getUri())) return u;
        }
        return null;
    }

    /** Ouvre le selecteur de dossier d'Android, directement sur Documents/Android si possible. */
    private void choisirDossier() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        i.putExtra(DocumentsContract.EXTRA_INITIAL_URI, Uri.parse(DOSSIER_PROPOSE));
        try {
            startActivityForResult(i, REQ_DOSSIER);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, "Sélecteur de dossier indisponible sur ce téléphone", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_DOSSIER || resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri dossier = data.getData();
        try {
            getContentResolver().takePersistableUriPermission(dossier, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception e) {
            Toast.makeText(this, "Ce dossier ne peut pas être mémorisé : " + e.getMessage(), Toast.LENGTH_LONG).show();
            return;
        }
        getSharedPreferences(REGLAGES, MODE_PRIVATE).edit().putString(CLE_DOSSIER, dossier.toString()).apply();
        verifierDonnees(true);
    }

    /** Cherche un fichier dans le dossier, sans tenir compte des majuscules (Article.xml, article.xml...). */
    private Doc trouver(Uri dossier, String nom) {
        Uri enfants = DocumentsContract.buildChildDocumentsUriUsingTree(
                dossier, DocumentsContract.getTreeDocumentId(dossier));
        String[] colonnes = {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED};
        try (Cursor c = getContentResolver().query(enfants, colonnes, null, null, null)) {
            if (c == null) return null;
            while (c.moveToNext()) {
                String n = c.getString(1);
                if (n != null && n.equalsIgnoreCase(nom)) {
                    return new Doc(DocumentsContract.buildDocumentUriUsingTree(dossier, c.getString(0)),
                            c.getLong(2), c.getLong(3));
                }
            }
        }
        return null;
    }

    private InputStream ouvrir(Doc d) throws Exception {
        InputStream is = getContentResolver().openInputStream(d.uri);
        if (is == null) throw new Exception("ouverture du fichier impossible");
        return is;
    }

    /** Envoie a la page l'etat des donnees : "acces", "lecture", "pret" ou "erreur". */
    private void etatDonnees(String etat, String message) {
        js("window.etatDonnees && window.etatDonnees({e:" + JSONObject.quote(etat)
                + ",m:" + JSONObject.quote(message)
                + ",a:" + catalogue.nbArticles()
                + ",c:" + catalogue.nbClients() + "})");
    }

    /**
     * Charge les donnees si necessaire : au demarrage, quand les fichiers ont change,
     * ou quand l'utilisateur le demande (forcer = vrai). A appeler sur le fil principal.
     */
    private void verifierDonnees(boolean forcer) {
        if (!pagePrete || chargementEnCours) return;
        final Uri dossier = dossierDonnees();
        if (dossier == null) {
            etatDonnees("acces", "Indiquez le dossier qui contient Article.xml et Client.xml"
                    + " (Stockage interne > Documents > Android).");
            return;
        }
        final Doc fArticles;
        final Doc fClients;
        try {
            fArticles = trouver(dossier, FICHIER_ARTICLES);
            fClients = trouver(dossier, FICHIER_CLIENTS);
        } catch (Exception e) {
            donneesChargees = false;
            etatDonnees("erreur", "Dossier illisible : " + e.getMessage() + ". Choisissez-le à nouveau.");
            return;
        }
        final String sigA = fArticles == null ? "absent" : fArticles.signature();
        final String sigC = fClients == null ? "absent" : fClients.signature();
        if (donneesChargees && !forcer && sigA.equals(signatureArticles) && sigC.equals(signatureClients)) {
            return;   // rien n'a change depuis la derniere lecture
        }
        if (fArticles == null && fClients == null) {
            donneesChargees = false;
            catalogue.viderArticles();
            catalogue.viderClients();
            etatDonnees("erreur", "Article.xml et Client.xml sont introuvables dans le dossier choisi."
                    + " Choisissez le dossier Documents > Android.");
            return;
        }

        chargementEnCours = true;
        etatDonnees("lecture", "Lecture des fichiers...");
        final File cache = new File(getFilesDir(), CACHE_ARTICLES);
        new Thread(() -> {
            String erreur = null;
            try {
                // Clients : petit fichier, relu a chaque fois
                if (fClients != null) catalogue.lireClients(Xml.newPullParser(), ouvrir(fClients));
                else catalogue.viderClients();

                // Articles : gros fichier, relu seulement s'il a change
                if (fArticles == null) {
                    catalogue.viderArticles();
                } else if (forcer || !catalogue.lireCache(cache, sigA)) {
                    catalogue.lireArticles(Xml.newPullParser(), ouvrir(fArticles), fArticles.taille,
                            pc -> etatDonnees("lecture", "Lecture de Article.xml : " + pc + " %"));
                    try {
                        catalogue.ecrireCache(cache, sigA);
                    } catch (Exception e) {
                        // Pas grave : le fichier sera simplement relu au prochain demarrage
                    }
                }
            } catch (OutOfMemoryError e) {
                erreur = "mémoire insuffisante pour charger les articles";
            } catch (Throwable t) {
                erreur = t.getMessage() != null ? t.getMessage() : t.toString();
            }
            final String err = erreur;
            runOnUiThread(() -> {
                chargementEnCours = false;
                if (err != null) {
                    donneesChargees = false;
                    etatDonnees("erreur", "Erreur de lecture : " + err);
                    return;
                }
                donneesChargees = true;
                signatureArticles = sigA;
                signatureClients = sigC;
                String manque = "";
                if (fArticles == null) manque = " Article.xml est introuvable dans le dossier choisi.";
                if (fClients == null) manque = " Client.xml est introuvable dans le dossier choisi.";
                etatDonnees("pret", catalogue.nbArticles() + " articles et "
                        + catalogue.nbClients() + " clients chargés." + manque);
            });
        }, "donnees").start();
    }

    // ====== Reconnaissance vocale ======
    private void demarrerEcoute() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ecouteEnAttente = true;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MICRO);
            return;
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            erreurJs("reconnaissance vocale absente du telephone (installez ou activez l'application Google)");
            return;
        }
        if (reco == null) {
            reco = SpeechRecognizer.createSpeechRecognizer(this);
            reco.setRecognitionListener(new Ecouteur());
        }
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "fr-FR");
        i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false);
        reco.cancel();
        reco.startListening(i);
    }

    private class Ecouteur implements RecognitionListener {
        @Override public void onResults(Bundle b) {
            ArrayList<String> l = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
            if (l != null && !l.isEmpty()) {
                js("window.resultatVoix(" + JSONObject.quote(l.get(0)) + ")");
            } else {
                erreurJs("rien compris, reessayez");
            }
        }
        @Override public void onError(int code) {
            String m;
            switch (code) {
                case SpeechRecognizer.ERROR_NO_MATCH: m = "rien compris, reessayez"; break;
                case SpeechRecognizer.ERROR_SPEECH_TIMEOUT: m = "aucune parole entendue"; break;
                case SpeechRecognizer.ERROR_NETWORK:
                case SpeechRecognizer.ERROR_NETWORK_TIMEOUT: m = "pas de reseau"; break;
                case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS: m = "micro non autorise"; break;
                case SpeechRecognizer.ERROR_RECOGNIZER_BUSY: m = "micro occupe, reessayez"; break;
                case SpeechRecognizer.ERROR_AUDIO: m = "probleme de micro"; break;
                default: m = "erreur " + code;
            }
            erreurJs(m);
        }
        @Override public void onReadyForSpeech(Bundle b) { js("window.pretVoix && window.pretVoix()"); }
        @Override public void onBeginningOfSpeech() {}
        @Override public void onRmsChanged(float v) {}
        @Override public void onBufferReceived(byte[] b) {}
        @Override public void onEndOfSpeech() {}
        @Override public void onPartialResults(Bundle b) {}
        @Override public void onEvent(int t, Bundle b) {}
    }

    private void js(String code) {
        runOnUiThread(() -> web.evaluateJavascript(code, null));
    }

    private void erreurJs(String message) {
        js("window.erreurVoix(" + JSONObject.quote(message) + ")");
    }

    // ====== Export CSV ======
    private void sauverCsv(String texte) {
        String nom = "commandes_" + new SimpleDateFormat("yyyy-MM-dd_HH'h'mm", Locale.FRANCE).format(new Date()) + ".csv";
        byte[] octets = texte.getBytes(StandardCharsets.UTF_8);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.MediaColumns.DISPLAY_NAME, nom);
                cv.put(MediaStore.MediaColumns.MIME_TYPE, "text/csv");
                cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) throw new Exception("creation impossible");
                try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                    os.write(octets);
                }
                Toast.makeText(this, "Enregistré dans Téléchargements : " + nom, Toast.LENGTH_LONG).show();
                // Propose d'envoyer le fichier (mail, WhatsApp, Drive...)
                Intent partage = new Intent(Intent.ACTION_SEND);
                partage.setType("text/csv");
                partage.putExtra(Intent.EXTRA_STREAM, uri);
                partage.putExtra(Intent.EXTRA_SUBJECT, nom);
                partage.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(Intent.createChooser(partage, "Envoyer le fichier CSV"));
            } else {
                File dossier = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                File f = new File(dossier, nom);
                try (OutputStream os = new FileOutputStream(f)) {
                    os.write(octets);
                }
                Toast.makeText(this, "Enregistré : " + f.getAbsolutePath(), Toast.LENGTH_LONG).show();
            }
        } catch (Exception e) {
            Toast.makeText(this, "Erreur d'enregistrement : " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    // ====== Permissions ======
    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode != REQ_MICRO) return;
        boolean ok = results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED;
        if (ecouteEnAttente) {
            ecouteEnAttente = false;
            if (ok) demarrerEcoute();
            else erreurJs("micro refuse : autorisez-le dans Parametres > Applications > Commandes");
        }
    }

    // Bouton retour du telephone : page 2 -> page 1, sinon quitter
    @Override
    public void onBackPressed() {
        web.evaluateJavascript(
            "(function(){var p=document.getElementById('page2');" +
            "if(p&&p.classList.contains('active')){document.getElementById('retour').click();return 1;}return 0;})()",
            v -> { if (!"1".equals(v)) super.onBackPressed(); });
    }

    @Override
    protected void onDestroy() {
        if (reco != null) reco.destroy();
        super.onDestroy();
    }
}

// =====================================================================
// Classe Catalogue : placee dans ce meme fichier pour que le depot GitHub
// n'ait qu'un seul fichier Java a recevoir (MainActivity.java).
// =====================================================================

/**
 * Donnees de l'application : articles (Article.xml) et clients (Client.xml).
 *
 * Les deux fichiers ont la meme forme (export WinDev) :
 *   WINDEV_TABLE > TABLE_CONTENU > une balise par rubrique.
 * Ils sont lus au fil de l'eau (Article.xml fait plus de 100 Mo), puis les articles
 * sont gardes dans un petit fichier interne pour que les demarrages suivants soient rapides.
 * La recherche d'article se fait ici, en Java, et non plus dans la page.
 */
final class Catalogue {

    static final class Article {
        final String code;   // Cdart
        final String lib;    // Libart (affiche)
        final String txt;    // texte de recherche : libelle + libelle 2, sans accents ni ponctuation
        final int nbMotsLib; // nombre de mots du libelle principal au debut de txt

        Article(String code, String lib, String txt, int nbMotsLib) {
            this.code = code;
            this.lib = lib;
            this.txt = txt;
            this.nbMotsLib = nbMotsLib;
        }
    }

    static final class Client {
        final String code;   // Cli
        final String nom;    // Rsclt
        final String ville;  // Ville
        final String cp;     // Cpost

        Client(String code, String nom, String ville, String cp) {
            this.code = code;
            this.nom = nom;
            this.ville = ville;
            this.cp = cp;
        }
    }

    /** Appele pendant la lecture d'un gros fichier, avec un pourcentage de 0 a 100. */
    interface Progression {
        void avance(int pourcent);
    }

    private interface Ligne {
        void ligne(String[] valeurs);
    }

    private static final String VERSION_CACHE = "v1";
    private static final String[] CHAMPS_ARTICLE = {"Cdart", "Libart", "Libart2"};
    private static final String[] CHAMPS_CLIENT = {"Cli", "Rsclt", "Ville", "Cpost"};

    private volatile ArrayList<Article> articles = new ArrayList<>();
    private volatile ArrayList<Client> clients = new ArrayList<>();

    int nbArticles() { return articles.size(); }
    int nbClients() { return clients.size(); }

    // ====== Fichiers ======

    /** Empreinte d'un fichier (taille et date) : change des que le fichier est remplace. */
    static String signature(long taille, long modifie) {
        return VERSION_CACHE + "|" + taille + "|" + modifie;
    }

    // ====== Lecture des XML ======

    private static void lire(XmlPullParser p, InputStream is, String[] champs, Ligne retour) throws Exception {
        p.setInput(is, null);   // l'encodage est lu dans l'en-tete du fichier
        String[] v = new String[champs.length];
        boolean dedans = false;
        int ev;
        while ((ev = p.next()) != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG) {
                String nom = p.getName();
                if ("TABLE_CONTENU".equals(nom)) {
                    dedans = true;
                    Arrays.fill(v, "");
                } else if (dedans) {
                    for (int i = 0; i < champs.length; i++) {
                        if (champs[i].equals(nom)) {
                            v[i] = p.nextText();
                            break;
                        }
                    }
                }
            } else if (ev == XmlPullParser.END_TAG && dedans && "TABLE_CONTENU".equals(p.getName())) {
                dedans = false;
                retour.ligne(v);
            }
        }
    }

    /** Lit Article.xml en entier (taille = taille du fichier, pour l'avancement). Retourne le nombre d'articles. */
    int lireArticles(XmlPullParser p, InputStream source, long taille, Progression prog) throws Exception {
        final ArrayList<Article> liste = new ArrayList<>(32768);
        try (InputStream is = new BufferedInputStream(new Compteur(source, taille, prog), 1 << 16)) {
            lire(p, is, CHAMPS_ARTICLE, v -> {
                String code = v[0].trim();
                String lib = nettoyer(v[1]);
                if (code.isEmpty() || lib.isEmpty()) return;
                String principal = adapter(preparer(lib));
                String suite = adapter(preparer(sansEtoiles(v[2])));
                String txt = suite.isEmpty() ? principal : (principal + " " + suite);
                liste.add(new Article(code, lib, txt, compterMots(principal)));
            });
        }
        liste.trimToSize();
        articles = liste;
        return liste.size();
    }

    /** Lit Client.xml en entier. Retourne le nombre de clients. */
    int lireClients(XmlPullParser p, InputStream source) throws Exception {
        final ArrayList<Client> liste = new ArrayList<>(1024);
        try (InputStream is = new BufferedInputStream(source, 1 << 16)) {
            lire(p, is, CHAMPS_CLIENT, v -> {
                String code = v[0].trim();
                String nom = nettoyer(v[1]);
                if (code.isEmpty() && nom.isEmpty()) return;
                liste.add(new Client(code, nom, nettoyer(v[2]), v[3].trim()));
            });
        }
        liste.trimToSize();
        clients = liste;
        return liste.size();
    }

    void viderClients() {
        clients = new ArrayList<>();
    }

    void viderArticles() {
        articles = new ArrayList<>();
    }

    // ====== Memorisation des articles (pour ne pas relire 100 Mo a chaque demarrage) ======

    void ecrireCache(File cache, String signature) throws IOException {
        File tmp = new File(cache.getPath() + ".tmp");
        try (BufferedWriter w = new BufferedWriter(
                new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8), 1 << 16)) {
            w.write(signature);
            w.write('\n');
            for (Article a : articles) {
                w.write(a.code);
                w.write('\t');
                w.write(a.lib);
                w.write('\t');
                w.write(a.txt);
                w.write('\t');
                w.write(Integer.toString(a.nbMotsLib));
                w.write('\n');
            }
        }
        if (cache.exists() && !cache.delete()) throw new IOException("remplacement impossible");
        if (!tmp.renameTo(cache)) throw new IOException("enregistrement impossible");
    }

    /** Recharge les articles memorises si le fichier Article.xml n'a pas change. */
    boolean lireCache(File cache, String signature) {
        if (!cache.isFile()) return false;
        ArrayList<Article> liste = new ArrayList<>(32768);
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(new FileInputStream(cache), StandardCharsets.UTF_8), 1 << 16)) {
            String premiere = r.readLine();
            if (premiere == null || !premiere.equals(signature)) return false;
            String l;
            while ((l = r.readLine()) != null) {
                String[] c = l.split("\t", -1);
                if (c.length != 4) continue;
                liste.add(new Article(c[0], c[1], c[2], Integer.parseInt(c[3])));
            }
        } catch (Exception e) {
            return false;
        }
        if (liste.isEmpty()) return false;
        liste.trimToSize();
        articles = liste;
        return true;
    }

    // ====== Normalisation du texte (meme logique que l'ancienne page) ======

    private static final Pattern ACCENTS = Pattern.compile("[\\u0300-\\u036f]+");
    private static final Pattern NON_ALNUM = Pattern.compile("[^a-z0-9]+");
    private static final Pattern LITRES = Pattern.compile("(\\d+)\\s+l\\b");
    private static final Pattern ETOILES_BLOC = Pattern.compile("\\*+[^*]*\\*+");
    private static final Pattern ETOILES = Pattern.compile("\\*+");
    private static final Pattern BLANCS = Pattern.compile("\\s+");
    private static final Pattern BORDS = Pattern.compile("^[ .]+|[ .]+$");

    // Erreurs frequentes de la reconnaissance vocale -> mot attendu
    private static final Map<String, String> CORRECTIONS = new HashMap<>();
    static {
        CORRECTIONS.put("mars", "mat");
        CORRECTIONS.put("max", "mat");
        CORRECTIONS.put("mac", "mat");
        CORRECTIONS.put("mate", "mat");
        CORRECTIONS.put("mathe", "mat");
        CORRECTIONS.put("litre", "l");
        CORRECTIONS.put("litres", "l");
    }

    static String nettoyer(String s) {
        if (s == null) return "";
        return BORDS.matcher(BLANCS.matcher(s).replaceAll(" ")).replaceAll("");
    }

    static String normaliser(String s) {
        if (s == null) return "";
        String t = Normalizer.normalize(s.toLowerCase(Locale.ROOT), Normalizer.Form.NFD);
        t = ACCENTS.matcher(t).replaceAll("");
        return NON_ALNUM.matcher(t).replaceAll(" ").trim();
    }

    private static String preparer(String s) {
        String n = normaliser(s);
        if (n.isEmpty()) return n;
        StringBuilder b = new StringBuilder(n.length());
        for (String w : n.split(" ")) {
            String c = CORRECTIONS.get(w);
            if (b.length() > 0) b.append(' ');
            b.append(c != null ? c : w);
        }
        return b.toString();
    }

    // "15 l" doit correspondre a "15L" du libelle
    private static String adapter(String s) {
        return LITRES.matcher(s).replaceAll("$1l");
    }

    private static String sansEtoiles(String s) {
        if (s == null) return "";
        return ETOILES.matcher(ETOILES_BLOC.matcher(s).replaceAll(" ")).replaceAll(" ");
    }

    private static int compterMots(String s) {
        if (s.isEmpty()) return 0;
        int n = 1;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == ' ') n++;
        return n;
    }

    // ====== Recherche d'article ======

    private static final class Trouve {
        final double score;
        final Article a;

        Trouve(double score, Article a) {
            this.score = score;
            this.a = a;
        }
    }

    /**
     * Cherche les n meilleurs articles pour la phrase dite.
     * Retourne du JSON : [{"c":code,"l":libelle,"s":score}, ...] du meilleur au moins bon.
     */
    String chercherArticles(String requete, int n) {
        ArrayList<Article> base = articles;
        String req = adapter(preparer(requete));
        if (base.isEmpty() || req.isEmpty()) return "[]";
        String[] mots = req.split(" ");

        ArrayList<Trouve> res = new ArrayList<>();
        for (Article a : base) {
            // Tri rapide : si aucun mot dit n'apparait dans le texte, le score serait negatif
            boolean candidat = false;
            for (String m : mots) {
                if (a.txt.contains(m)) { candidat = true; break; }
            }
            if (!candidat) continue;

            String[] ws = a.txt.split(" ");
            double score = 0;
            for (String m : mots) {
                if (contient(ws, ws.length, m)) score += 3;
                else if (commencePar(ws, ws.length, m)) score += 2;
                else if (a.txt.contains(m)) score += 1;
                else score -= 2;
            }
            // Malus pour les mots du libelle principal qui n'ont pas ete dits
            int nonDits = 0;
            int limite = Math.min(a.nbMotsLib, ws.length);
            for (int i = 0; i < limite; i++) {
                String w = ws[i];
                boolean dit = false;
                for (String m : mots) {
                    if (w.startsWith(m)) { dit = true; break; }
                }
                if (!dit) nonDits++;
            }
            score -= nonDits * 0.5;
            if (score > 0) res.add(new Trouve(score, a));
        }

        Collections.sort(res, (x, y) -> {
            int c = Double.compare(y.score, x.score);
            return c != 0 ? c : Integer.compare(x.a.lib.length(), y.a.lib.length());
        });

        StringBuilder b = new StringBuilder("[");
        for (int i = 0; i < res.size() && i < n; i++) {
            Trouve t = res.get(i);
            if (i > 0) b.append(',');
            b.append("{\"c\":").append(json(t.a.code))
             .append(",\"l\":").append(json(t.a.lib))
             .append(",\"s\":").append(t.score).append('}');
        }
        return b.append(']').toString();
    }

    private static boolean contient(String[] ws, int n, String m) {
        for (int i = 0; i < n; i++) if (ws[i].equals(m)) return true;
        return false;
    }

    private static boolean commencePar(String[] ws, int n, String m) {
        for (int i = 0; i < n; i++) if (ws[i].startsWith(m)) return true;
        return false;
    }

    // ====== Clients (liste courte : envoyee telle quelle a la page) ======

    /** JSON : [[code, nom, ville, code postal], ...] */
    String clientsJson() {
        ArrayList<Client> base = clients;
        StringBuilder b = new StringBuilder(base.size() * 64 + 2).append('[');
        boolean premier = true;
        for (Client c : base) {
            if (!premier) b.append(',');
            premier = false;
            b.append('[').append(json(c.code)).append(',').append(json(c.nom)).append(',')
             .append(json(c.ville)).append(',').append(json(c.cp)).append(']');
        }
        return b.append(']').toString();
    }

    static String json(String s) {
        StringBuilder b = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c < 0x20 || c == 0x2028 || c == 0x2029) b.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
            else b.append(c);
        }
        return b.append('"').toString();
    }

    // ====== Lecture d'un fichier avec suivi de l'avancement ======

    private static final class Compteur extends FilterInputStream {
        private final long total;
        private final Progression prog;
        private long lus = 0;
        private int dernier = -1;

        Compteur(InputStream source, long taille, Progression prog) {
            super(source);
            this.total = Math.max(1, taille);
            this.prog = prog;
        }

        private void compter(long n) {
            if (n <= 0 || prog == null) return;
            lus += n;
            int pc = (int) Math.min(100, lus * 100 / total);
            if (pc != dernier) {
                dernier = pc;
                prog.avance(pc);
            }
        }

        @Override
        public int read() throws IOException {
            int r = super.read();
            if (r >= 0) compter(1);
            return r;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int r = super.read(b, off, len);
            compter(r);
            return r;
        }
    }
}
