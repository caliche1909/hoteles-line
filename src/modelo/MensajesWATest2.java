package modelo;

import java.awt.AWTException;
import java.awt.Dimension;
import java.awt.Robot;
import java.awt.Toolkit;
import java.awt.event.KeyEvent;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URLEncoder;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import javax.swing.JDialog;
import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;
import org.openqa.selenium.By;
import org.openqa.selenium.Keys;
import org.openqa.selenium.SessionNotCreatedException;
import org.openqa.selenium.StaleElementReferenceException;
import org.openqa.selenium.TimeoutException;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebDriverException;
import org.openqa.selenium.WebElement;
import org.openqa.selenium.chrome.ChromeDriver;
import org.openqa.selenium.chrome.ChromeOptions;
import io.github.bonigarcia.wdm.WebDriverManager;

public class MensajesWATest2 {

    /** Tiempo máximo para que WhatsApp Web cargue y abra el chat (con la sesión ya iniciada). */
    private static final int SEG_ESPERA_CHAT = 60;
    /** Tiempo máximo para que el usuario escanee el QR y WhatsApp termine de cargar. */
    private static final int SEG_ESPERA_LOGIN = 180;
    /** Tiempo máximo para confirmar que el mensaje salió del cuadro de texto. */
    private static final int SEG_ESPERA_ENVIO = 20;
    /** Tiempo mínimo que se deja abierto WhatsApp después de enviar, para que el mensaje alcance a salir. */
    private static final int MS_MINIMO_TRAS_ENVIO = 3000;
    /** Tiempo máximo que un mensaje espera en la fila a que termine el anterior (el peor caso de un envío es ~5 min). */
    private static final int MIN_ESPERA_TURNO = 10;

    // ---------------------------------------------------------------------------------
    // Envíos independientes. El perfil chromeWA (donde vive la sesión de WhatsApp) solo lo
    // puede usar UN Chrome a la vez: si se intenta abrir un segundo Chrome con el mismo
    // perfil, Chrome no arranca y el mensaje no sale. Por eso:
    //  1. Los mensajes se envían en fila, uno detrás de otro (TURNO_ENVIO dentro del
    //     programa y el archivo chromeWA.lock si el programa está abierto dos veces).
    //  2. Con el turno tomado, nadie más está usando el perfil; si aun así está ocupado es
    //     un Chrome que quedó abierto de un envío anterior (el programa se cerró de golpe,
    //     falló el cierre, etc.) y se cierra antes de abrir el nuevo.
    // ---------------------------------------------------------------------------------

    /** Turno de envío dentro del programa (fila justa: el primero que llega, sale primero). */
    private static final ReentrantLock TURNO_ENVIO = new ReentrantLock(true);

    // ---------------------------------------------------------------------------------
    // Selectores de WhatsApp Web. WhatsApp cambia su HTML con frecuencia, por eso cada
    // selector incluye varias alternativas (versiones nuevas, versiones viejas, español
    // e inglés). Si WhatsApp vuelve a cambiar, normalmente basta con actualizar esta lista.
    // ---------------------------------------------------------------------------------

    /** Código QR (sesión no iniciada). Hoy: canvas con aria-label "Escanea este código QR..." dentro de div[data-ref]. */
    private static final By QR = By.cssSelector(
            "div[data-ref] canvas, canvas[aria-label*='QR'], canvas[aria-label='Scan me!'], div[data-testid='qrcode']");

    /** Botón de enviar del chat (solo aparece cuando el cuadro de texto tiene contenido). */
    private static final By BOTON_ENVIAR = By.cssSelector(
            "button[aria-label='Enviar'], button[aria-label='Send'], "
            + "div[role='button'][aria-label='Enviar'], div[role='button'][aria-label='Send'], "
            + "button[data-testid='send'], span[data-icon='send'], span[data-icon='wds-ic-send-filled']");

    /** Cuadro de texto donde queda escrito el mensaje (en el pie del chat). */
    private static final By CAJA_MENSAJE = By.cssSelector(
            "footer div[contenteditable='true'], div[contenteditable='true'][data-tab='10']");

    /** Aviso "El número de teléfono compartido a través de la dirección URL no es válido". */
    private static final By NUMERO_INVALIDO = By.xpath(
            "//*[contains(text(),'no es válido') or contains(text(),'is invalid')]");

    /** Ícono de reloj de un mensaje que todavía no ha salido hacia el servidor. */
    private static final By MENSAJE_PENDIENTE = By.cssSelector("span[data-icon='msg-time']");

    private enum Estado { CHAT_LISTO, QR, NUMERO_INVALIDO, TIMEOUT }

    private WebDriver driver;
    private String localPath;
    /** Cierra Chrome si el programa se cierra mientras se está enviando un mensaje. */
    private Thread cierreAlSalir;
    /** Archivo chromeWA.lock bloqueado mientras este envío tiene el turno. */
    private FileChannel turnoEntreProgramas;

    public MensajesWATest2() {
        try {
            localPath = new java.io.File(".").getCanonicalPath();
        } catch (IOException e) {
            JOptionPane.showMessageDialog(null, "Error! no se pudo conectar WhatsApp Web \nTIPO: " + e);
        }
    }

    public void iniciarDriver() {
        if (driver == null) {
            try {
                System.out.println("[WA-INIT] Configurando WebDriverManager...");
                // WebDriverManager se actualiza automáticamente con cada nueva versión de Chrome
                WebDriverManager.chromedriver().setup();

                String userDataDir = carpetaPerfil();
                System.out.println("[WA-INIT] Perfil de Chrome (sesión de WhatsApp): " + userDataDir);
                ChromeOptions optionsGoo = new ChromeOptions();
                // Opciones para mejorar rendimiento y evitar conflictos
                optionsGoo.addArguments(
                    "--no-sandbox",
                    "--disable-notifications",
                    "--disable-gpu",
                    "--disable-dev-shm-usage",
                    "--disable-extensions",
                    "--disable-popup-blocking",
                    "--start-maximized",
                    // Evita que Chrome "congele" WhatsApp cuando la ventana queda detrás de otras
                    "--disable-background-timer-throttling",
                    "--disable-backgrounding-occluded-windows",
                    "--disable-renderer-backgrounding",
                    // Si un Chrome anterior se cerró a la fuerza, no mostrar "¿Restaurar páginas?"
                    "--hide-crash-restore-bubble",
                    "--remote-debugging-port=0",  // Puerto dinámico para evitar conflictos
                    "--user-data-dir=" + userDataDir
                );
                // Silenciar logs innecesarios
                optionsGoo.addArguments("--log-level=3");
                optionsGoo.setExperimentalOption("excludeSwitches", new String[]{"enable-logging"});

                // Hasta 2 intentos: si el perfil quedó ocupado por un Chrome anterior, se cierra y se reintenta
                for (int intento = 1; driver == null; intento++) {
                    cerrarChromeHuerfano(userDataDir);
                    System.out.println("[WA-INIT] Iniciando Chrome...");
                    try {
                        driver = new ChromeDriver(optionsGoo);
                    } catch (SessionNotCreatedException e) {
                        if (intento >= 2) {
                            throw e;
                        }
                        System.out.println("[WA-INIT] Chrome no arrancó (" + primeraLinea(e) + "); reintentando...");
                        Thread.sleep(2000);
                    }
                }
                System.out.println("[WA-INIT] ✓ Driver iniciado correctamente");

                // Si el programa se cierra mientras se envía, cerrar también este Chrome
                cierreAlSalir = new Thread(this::cerrarDriver, "WA-cerrar-chrome");
                Runtime.getRuntime().addShutdownHook(cierreAlSalir);

                // Que una página lenta no deje el envío colgado (la espera del chat la controla esperarEstado)
                driver.manage().timeouts().pageLoadTimeout(Duration.ofSeconds(SEG_ESPERA_CHAT));

                // Enviar ventana al fondo
                enviarVentanaAlFondo();

            } catch (SessionNotCreatedException e) {
                System.err.println("[WA-INIT] ❌ Error SessionNotCreatedException: " + e.getMessage());
                System.err.println("[WA-INIT] Posible causa: el perfil chromeWA está ocupado por otro Chrome que no se pudo cerrar");
                cerrarDriver();
                throw new RuntimeException("No se pudo iniciar Chrome para WhatsApp. Cierra todas las ventanas de Chrome e intenta nuevamente.", e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                cerrarDriver();
                throw new RuntimeException("Inicio de Chrome para WhatsApp interrumpido", e);
            } catch (Exception e) {
                System.err.println("[WA-INIT] ❌ Error inesperado: " + e.getClass().getSimpleName());
                System.err.println("[WA-INIT] Mensaje: " + e.getMessage());
                cerrarDriver();
                throw new RuntimeException("Error al inicializar Chrome para WhatsApp: " + e.getMessage(), e);
            }
        }
    }

    private void enviarVentanaAlFondo() {
        try {
            Thread.sleep(100);
            Robot robot = new Robot();
            robot.keyPress(KeyEvent.VK_ALT);
            robot.keyPress(KeyEvent.VK_TAB);
            robot.keyRelease(KeyEvent.VK_ALT);
            robot.keyRelease(KeyEvent.VK_TAB);
        } catch (AWTException | InterruptedException e) {
            // Ignorar - no es crítico
        }
    }

    public boolean enviarMensaje(String telefono, String mensaje) {
        System.out.println("[WA] === INICIANDO ENVIO DE MENSAJE ===");

        // WhatsApp espera solo dígitos (indicativo + número), sin '+', espacios ni guiones.
        // El '+' en una URL se interpreta como espacio.
        String numero = normalizarTelefono(telefono);
        if (numero.isEmpty()) {
            System.out.println("[WA] Teléfono vacío o inválido: '" + telefono + "'");
            return false;
        }
        String url = "https://web.whatsapp.com/send?phone=" + numero + "&text=" + codificar(mensaje);

        boolean tieneTurno = false;
        try {
            // 1) Fila dentro del programa: si otro mensaje se está enviando, esperar a que termine
            if (TURNO_ENVIO.isLocked()) {
                System.out.println("[WA] Otro mensaje de WhatsApp se está enviando; esperando turno...");
            }
            tieneTurno = TURNO_ENVIO.tryLock(MIN_ESPERA_TURNO, TimeUnit.MINUTES);
            if (!tieneTurno) {
                System.out.println("[WA] ❌ El envío anterior no terminó en " + MIN_ESPERA_TURNO + " minutos; este mensaje no se envió");
                return false;
            }
            // 2) Fila entre programas, por si el programa está abierto dos veces
            if (!tomarTurnoEntreProgramas()) {
                System.out.println("[WA] ❌ Otra ventana del programa lleva más de " + MIN_ESPERA_TURNO + " minutos enviando; este mensaje no se envió");
                return false;
            }
            return enviarEnSuTurno(numero, url);

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            System.out.println("[WA] Envío interrumpido mientras esperaba turno");
            return false;
        } finally {
            soltarTurnoEntreProgramas();
            if (tieneTurno) {
                TURNO_ENVIO.unlock();
            }
        }
    }

    /** Envía el mensaje. Solo se llama con el turno tomado: nadie más está usando el perfil chromeWA. */
    private boolean enviarEnSuTurno(String numero, String url) {
        JDialog avisoQR = null;
        try {
            // Iniciar driver si es necesario
            if (driver == null) {
                iniciarDriver();
            }

            System.out.println("[WA] Abriendo chat de WhatsApp Web con " + numero + "...");
            abrir(url);

            // Esperar a que pase algo: chat abierto, QR, o aviso de número inválido
            Estado estado = esperarEstado(SEG_ESPERA_CHAT, true);

            if (estado == Estado.QR) {
                System.out.println("[WA] Sesión no iniciada: se requiere escanear el código QR");
                traerVentanaAlFrente();
                avisoQR = mostrarAvisoQR();

                // Mientras el QR siga en pantalla se sigue esperando a que el usuario lo escanee
                estado = esperarEstado(SEG_ESPERA_LOGIN, false);

                if (estado == Estado.TIMEOUT) {
                    if (!driver.findElements(QR).isEmpty()) {
                        estado = Estado.QR; // el QR nunca se escaneó
                    } else {
                        // La sesión se inició pero WhatsApp no abrió el chat por sí solo: abrirlo de nuevo
                        System.out.println("[WA] Sesión iniciada, abriendo nuevamente el chat...");
                        abrir(url);
                        estado = esperarEstado(SEG_ESPERA_CHAT, true);
                    }
                }
                cerrarAviso(avisoQR);
                avisoQR = null;
            }

            switch (estado) {
                case CHAT_LISTO:
                    break;
                case NUMERO_INVALIDO:
                    System.out.println("[WA] ❌ WhatsApp indica que el número " + numero + " no es válido");
                    avisar("Mensaje de WhatsApp NO enviado.\n\n"
                            + "WhatsApp indica que el número +" + numero + " no es válido\n"
                            + "o no tiene WhatsApp. Revisa el indicativo del país y el teléfono.");
                    return false;
                case QR:
                    System.out.println("[WA] ❌ No se inició sesión en WhatsApp Web a tiempo");
                    avisar("Mensaje de WhatsApp NO enviado.\n\n"
                            + "No se inició sesión en WhatsApp Web (no se escaneó el código QR a tiempo).");
                    return false;
                default:
                    System.out.println("[WA] ❌ El chat no se abrió a tiempo (¿sin internet, o WhatsApp Web cambió su página?)");
                    return false;
            }

            if (pulsarEnviar()) {
                System.out.println("[WA] ✅ MENSAJE ENVIADO EXITOSAMENTE");
                return true;
            }
            System.out.println("[WA] ❌ No se pudo enviar el mensaje (el texto no salió del cuadro de mensaje)");
            return false;

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            System.out.println("[WA] Envío interrumpido");
            return false;
        } catch (Exception e) {
            System.out.println("[WA] ERROR: " + e.getMessage());
            return false;
        } finally {
            cerrarAviso(avisoQR);
            cerrarDriver();
        }
    }

    /**
     * Revisa la página una vez y dice en qué estado está. Devuelve null si
     * WhatsApp todavía está cargando.
     */
    private Estado detectarEstado() {
        if (buscarVisible(BOTON_ENVIAR) != null) {
            return Estado.CHAT_LISTO;
        }
        WebElement caja = buscarVisible(CAJA_MENSAJE);
        if (caja != null) {
            // Chat abierto: está listo cuando el texto del mensaje ya quedó escrito en el cuadro
            return caja.getText().trim().isEmpty() ? null : Estado.CHAT_LISTO;
        }
        // Solo se busca el aviso de número inválido si el chat no se abrió, para no
        // confundirlo con mensajes anteriores de la conversación
        if (!driver.findElements(NUMERO_INVALIDO).isEmpty()) {
            return Estado.NUMERO_INVALIDO;
        }
        if (!driver.findElements(QR).isEmpty()) {
            return Estado.QR;
        }
        return null;
    }

    /**
     * Espera hasta que la página llegue a un estado conocido.
     *
     * @param detenerseEnQR si es false, se sigue esperando mientras el QR esté en
     *                      pantalla (el usuario lo está escaneando)
     */
    private Estado esperarEstado(int maxSegundos, boolean detenerseEnQR) throws InterruptedException {
        long limite = System.currentTimeMillis() + maxSegundos * 1000L;
        while (System.currentTimeMillis() < limite) {
            Estado estado;
            try {
                estado = detectarEstado();
            } catch (StaleElementReferenceException e) {
                estado = null; // la página cambió mientras se revisaba; reintentar
            }
            if (estado != null && (estado != Estado.QR || detenerseEnQR)) {
                return estado;
            }
            Thread.sleep(500);
        }
        return Estado.TIMEOUT;
    }

    /** Envía el mensaje con el botón Enviar o, si no se encuentra, con Enter en el cuadro de texto. */
    private boolean pulsarEnviar() throws InterruptedException {
        WebElement boton = buscarVisible(BOTON_ENVIAR);
        boolean pulsado = false;
        if (boton != null) {
            try {
                System.out.println("[WA] Botón encontrado, enviando mensaje...");
                boton.click();
                pulsado = true;
            } catch (WebDriverException e) {
                System.out.println("[WA] No se pudo hacer clic en el botón: " + e.getClass().getSimpleName());
            }
        }
        if (!pulsado) {
            WebElement caja = buscarVisible(CAJA_MENSAJE);
            if (caja == null) {
                return false;
            }
            System.out.println("[WA] Enviando mensaje con la tecla Enter...");
            caja.sendKeys(Keys.ENTER);
        }
        return confirmarEnvio();
    }

    /**
     * Confirma que el mensaje salió del cuadro de texto y espera a que deje de
     * estar pendiente (ícono de reloj) antes de cerrar el navegador.
     */
    private boolean confirmarEnvio() throws InterruptedException {
        long limite = System.currentTimeMillis() + SEG_ESPERA_ENVIO * 1000L;
        long momentoEnviado = -1;
        while (System.currentTimeMillis() < limite) {
            Thread.sleep(500);
            try {
                if (momentoEnviado < 0) {
                    WebElement caja = buscarVisible(CAJA_MENSAJE);
                    boolean cajaVacia = (caja != null)
                            ? caja.getText().trim().isEmpty()
                            : buscarVisible(BOTON_ENVIAR) == null;
                    if (cajaVacia) {
                        momentoEnviado = System.currentTimeMillis();
                    }
                } else if (System.currentTimeMillis() - momentoEnviado >= MS_MINIMO_TRAS_ENVIO
                        && driver.findElements(MENSAJE_PENDIENTE).isEmpty()) {
                    return true;
                }
            } catch (StaleElementReferenceException e) {
                // la página cambió mientras se revisaba; reintentar
            }
        }
        if (momentoEnviado >= 0) {
            System.out.println("[WA] ⚠ El mensaje sigue pendiente (reloj); WhatsApp lo enviará la próxima vez que se abra");
            return true;
        }
        return false;
    }

    private WebElement buscarVisible(By selector) {
        for (WebElement elemento : driver.findElements(selector)) {
            try {
                if (elemento.isDisplayed()) {
                    return elemento;
                }
            } catch (StaleElementReferenceException e) {
                // el elemento desapareció; probar el siguiente
            }
        }
        return null;
    }

    /** Trae la ventana de Chrome al frente para que se pueda escanear el QR. */
    private void traerVentanaAlFrente() {
        try {
            driver.switchTo().window(driver.getWindowHandle());
            driver.manage().window().minimize();
            driver.manage().window().maximize();
        } catch (Exception e) {
            System.out.println("[WA] No se pudo traer Chrome al frente: " + e.getMessage());
        }
    }

    /**
     * Muestra un aviso NO bloqueante para escanear el QR. Se cierra solo cuando
     * termina la espera, así el mensaje se envía apenas se inicie la sesión.
     */
    private JDialog mostrarAvisoQR() {
        final JDialog[] dialogo = new JDialog[1];
        Runnable crear = () -> {
            JOptionPane panel = new JOptionPane(
                    "***FALTA INICIO DE SESIÓN EN WHATSAPP***\n\n"
                    + "1-> Ve a la ventana de Chrome con WhatsApp Web.\n"
                    + "2-> En el celular: WhatsApp > Dispositivos vinculados > Vincular un dispositivo.\n"
                    + "3-> Escanea el código QR.\n\n"
                    + "El mensaje se enviará solo cuando se inicie la sesión.\n"
                    + "Este aviso se cierra automáticamente (máximo " + (SEG_ESPERA_LOGIN / 60) + " minutos).",
                    JOptionPane.INFORMATION_MESSAGE);
            JDialog d = panel.createDialog(null, "WhatsApp");
            d.setModal(false);
            d.setAlwaysOnTop(true);
            // En la esquina inferior derecha, para no tapar el código QR
            Dimension pantalla = Toolkit.getDefaultToolkit().getScreenSize();
            d.setLocation(pantalla.width - d.getWidth() - 20, pantalla.height - d.getHeight() - 60);
            d.setVisible(true);
            dialogo[0] = d;
        };
        try {
            if (SwingUtilities.isEventDispatchThread()) {
                crear.run();
            } else {
                SwingUtilities.invokeAndWait(crear);
            }
        } catch (Exception e) {
            System.out.println("[WA] No se pudo mostrar el aviso del QR: " + e.getMessage());
        }
        return dialogo[0];
    }

    private void cerrarAviso(JDialog aviso) {
        if (aviso != null) {
            SwingUtilities.invokeLater(aviso::dispose);
        }
    }

    /** Muestra un mensaje al usuario sin bloquear el proceso de envío. */
    private void avisar(String texto) {
        SwingUtilities.invokeLater(() ->
                JOptionPane.showMessageDialog(null, texto, "WhatsApp", JOptionPane.WARNING_MESSAGE));
    }

    private static String normalizarTelefono(String telefono) {
        return telefono == null ? "" : telefono.replaceAll("[^0-9]", "");
    }

    /** Codifica el texto para la URL. Los espacios van como %20 (no '+') para que WhatsApp los respete. */
    private static String codificar(String mensaje) {
        return URLEncoder.encode(mensaje == null ? "" : mensaje, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private String carpetaPerfil() {
        return localPath + "\\chromeWA";
    }

    /** Abre la URL sin quedarse colgado si la página tarda en cargar. */
    private void abrir(String url) {
        try {
            driver.get(url);
        } catch (TimeoutException e) {
            System.out.println("[WA] WhatsApp Web tarda en cargar; se sigue esperando el chat...");
        }
    }

    // ---------------------------------------------------------------------------------
    // Turno entre programas y limpieza de Chrome que quedó abierto
    // ---------------------------------------------------------------------------------

    /**
     * Bloquea el archivo chromeWA.lock para que dos ventanas del programa abiertas a la vez
     * no usen el perfil al mismo tiempo. Si el programa se cierra de golpe, Windows suelta el
     * bloqueo solo. Devuelve false si otra ventana no terminó de enviar a tiempo.
     */
    private boolean tomarTurnoEntreProgramas() throws InterruptedException {
        Path archivo = Paths.get(localPath, "chromeWA.lock");
        long limite = System.currentTimeMillis() + MIN_ESPERA_TURNO * 60_000L;
        boolean avisado = false;
        while (true) {
            FileChannel canal = null;
            try {
                canal = FileChannel.open(archivo, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                FileLock bloqueo = canal.tryLock();
                if (bloqueo != null) {
                    turnoEntreProgramas = canal; // el bloqueo se suelta al cerrar el canal
                    return true;
                }
            } catch (OverlappingFileLockException e) {
                // Lo tiene otro hilo de este mismo programa: se espera igual
            } catch (IOException e) {
                cerrarSilencioso(canal);
                System.out.println("[WA] ⚠ No se pudo usar " + archivo + " (" + e.getMessage() + "); se continúa sin este control");
                return true;
            }
            cerrarSilencioso(canal);
            if (!avisado) {
                System.out.println("[WA] Otra ventana del programa está enviando un mensaje; esperando turno...");
                avisado = true;
            }
            if (System.currentTimeMillis() > limite) {
                return false;
            }
            Thread.sleep(1000);
        }
    }

    private void soltarTurnoEntreProgramas() {
        cerrarSilencioso(turnoEntreProgramas);
        turnoEntreProgramas = null;
    }

    private static void cerrarSilencioso(FileChannel canal) {
        if (canal != null) {
            try {
                canal.close();
            } catch (IOException e) {
                // Ignorar
            }
        }
    }

    /** Chrome mantiene bloqueado el archivo "lockfile" del perfil mientras está abierto. */
    private static boolean perfilEnUso(String carpetaPerfil) {
        Path lockfile = Paths.get(carpetaPerfil, "lockfile");
        if (!Files.exists(lockfile)) {
            return false;
        }
        try (FileChannel canal = FileChannel.open(lockfile, StandardOpenOption.WRITE)) {
            return false;
        } catch (FileSystemException e) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Si un Chrome de un envío anterior quedó abierto (el programa se cerró de golpe, falló el
     * cierre, etc.) el perfil queda ocupado y ningún mensaje nuevo podría salir. Como este envío
     * ya tiene el turno, ese Chrome no lo está usando nadie: se cierra junto con su chromedriver.
     */
    private void cerrarChromeHuerfano(String carpetaPerfil) throws InterruptedException {
        if (!perfilEnUso(carpetaPerfil)) {
            return;
        }
        System.out.println("[WA] ⚠ El perfil de WhatsApp está ocupado por un Chrome de un envío anterior; cerrándolo...");
        List<ProcessHandle> procesos = buscarChromeConPerfil(carpetaPerfil);
        for (ProcessHandle chrome : procesos) {
            Optional<ProcessHandle> padre = chrome.parent();
            chrome.descendants().forEach(ProcessHandle::destroyForcibly);
            chrome.destroyForcibly();
            // El chromedriver que lo controlaba también quedó sin uso
            padre.filter(p -> esEjecutable(p, "chromedriver.exe")).ifPresent(ProcessHandle::destroyForcibly);
        }
        long limite = System.currentTimeMillis() + 10_000;
        while (perfilEnUso(carpetaPerfil) && System.currentTimeMillis() < limite) {
            Thread.sleep(300);
        }
        if (perfilEnUso(carpetaPerfil)) {
            System.out.println("[WA] ⚠ El perfil sigue ocupado (" + procesos.size() + " procesos de Chrome encontrados con ese perfil)");
        } else {
            System.out.println("[WA] ✓ Chrome anterior cerrado; el perfil quedó libre");
        }
    }

    /**
     * Busca los procesos chrome.exe abiertos con este perfil. Java no puede leer la línea de
     * comandos de otros procesos en Windows, así que se le pregunta a PowerShell.
     */
    private static List<ProcessHandle> buscarChromeConPerfil(String carpetaPerfil) {
        List<ProcessHandle> encontrados = new ArrayList<>();
        String script = "[Console]::OutputEncoding = New-Object System.Text.UTF8Encoding $false; "
                + "Get-CimInstance Win32_Process -Filter \"Name='chrome.exe'\" | "
                + "ForEach-Object { '' + $_.ProcessId + '|' + $_.CommandLine }";
        String codificado = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
        String buscado = carpetaPerfil.toLowerCase();
        try {
            Process ps = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive",
                    "-EncodedCommand", codificado).redirectErrorStream(true).start();
            try (BufferedReader lector = new BufferedReader(new InputStreamReader(ps.getInputStream(), StandardCharsets.UTF_8))) {
                String linea;
                while ((linea = lector.readLine()) != null) {
                    int separador = linea.indexOf('|');
                    if (separador <= 0) {
                        continue;
                    }
                    String comando = linea.substring(separador + 1).toLowerCase();
                    int posicion = comando.indexOf(buscado);
                    int fin = posicion + buscado.length();
                    // Que sea exactamente esta carpeta (no, por ejemplo, "chromeWA2")
                    boolean coincide = posicion >= 0 && comando.contains("--user-data-dir")
                            && (fin >= comando.length() || !Character.isLetterOrDigit(comando.charAt(fin)));
                    if (coincide) {
                        try {
                            long pid = Long.parseLong(linea.substring(0, separador).replace("\uFEFF", "").trim());
                            ProcessHandle.of(pid).ifPresent(encontrados::add);
                        } catch (NumberFormatException e) {
                            // línea inesperada: ignorar
                        }
                    }
                }
            }
            if (!ps.waitFor(30, TimeUnit.SECONDS)) {
                ps.destroyForcibly();
            }
        } catch (IOException e) {
            System.out.println("[WA] ⚠ No se pudieron listar los procesos de Chrome: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return encontrados;
    }

    private static boolean esEjecutable(ProcessHandle proceso, String nombre) {
        return proceso.info().command()
                .map(c -> c.toLowerCase().endsWith("\\" + nombre))
                .orElse(false);
    }

    private static String primeraLinea(Throwable e) {
        String mensaje = String.valueOf(e.getMessage());
        int salto = mensaje.indexOf('\n');
        return salto < 0 ? mensaje : mensaje.substring(0, salto);
    }

    public synchronized void cerrarDriver() {
        // Ya no hace falta cerrar Chrome al salir del programa (se cierra aquí)
        if (cierreAlSalir != null && Thread.currentThread() != cierreAlSalir) {
            try {
                Runtime.getRuntime().removeShutdownHook(cierreAlSalir);
            } catch (IllegalStateException e) {
                // El programa ya se está cerrando
            }
            cierreAlSalir = null;
        }
        if (driver != null) {
            try {
                System.out.println("[WA] Cerrando navegador y liberando recursos...");
                driver.quit();
                System.out.println("[WA] ✓ Navegador cerrado correctamente");
            } catch (Exception e) {
                System.err.println("[WA] ⚠ Error al cerrar driver: " + e.getMessage());
            } finally {
                driver = null;
            }
        }
    }

    public static void main(String[] args) {
        System.out.println("=== PRUEBA DE ENVIO WHATSAPP ===");
        MensajesWATest2 mensajesWA = new MensajesWATest2();

        String telefono = "+573232951780";
        String mensaje = "Hola, esto es una prueba desde MensajesWATest2!";

        boolean resultado = mensajesWA.enviarMensaje(telefono, mensaje);

        if (resultado) {
            System.out.println("✅ Mensaje enviado exitosamente!");
        } else {
            System.out.println("❌ No se pudo enviar el mensaje.");
        }
    }
}
