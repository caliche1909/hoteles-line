package modelo;

/**
 * Envío de mensajes de WhatsApp usado por Reserva e IngresoExtra.
 *
 * Antes tenía su propia lógica (con selectores viejos de WhatsApp Web) y abría su propio
 * Chrome con el mismo perfil chromeWA, por lo que podía chocar con los envíos de Registros.
 * Ahora delega en {@link MensajesWATest2}, así todos los mensajes del programa usan la misma
 * lógica y salen en la misma fila, uno detrás de otro.
 */
public class MensajesWATest {

    /**
     * Envía el mensaje al teléfono indicado.
     *
     * @param telefono indicativo del país + número (puede traer '+', espacios o guiones)
     * @param mensaje  texto del mensaje, sin codificar
     * @return true si el mensaje salió
     */
    public boolean sendMessages(String telefono, String mensaje) {
        return new MensajesWATest2().enviarMensaje(telefono, mensaje);
    }

    public static void main(String[] args) {
        MensajesWATest tester = new MensajesWATest();
        String telefono = "+573232951780";
        String mensaje = "¡Hola! Este es un mensaje de prueba.";

        if (tester.sendMessages(telefono, mensaje)) {
            System.out.println("Mensaje enviado correctamente.");
        } else {
            System.out.println("Fallo al enviar el mensaje.");
        }
    }
}
