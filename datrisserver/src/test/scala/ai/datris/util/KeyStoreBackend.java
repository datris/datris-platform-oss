package ai.datris.util;

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

/** Story: Key and secret writes refuse to proceed when the store could not be
 * read (plans/stories/api-key-store-write-after-failed-read.md).
 *
 * The Java shell of {@code KeyStoreFake}'s backend. Java, so that it compiles
 * both before and after the story adds {@code tryGetSecretMapVersioned} and
 * {@code writeSecretCas} to {@code SecretsManagerUtility} (a Java method
 * overrides an interface default without a modifier; a Scala one cannot do
 * both), and so that a checked exception (DatrisException and anything built
 * on it) reaches the caller as thrown, not wrapped the way a
 * {@code java.lang.reflect.Proxy} wraps it. Every call is handed by name to
 * {@link Calls}. {@code writeSecretCas} is declared for each shape the story
 * leaves open (java or Scala map, long or Long version). */
public final class KeyStoreBackend implements SecretsManagerUtility {

    public interface Calls {
        Object call(String method, Object[] args) throws Throwable;
    }

    private final Calls calls;

    public KeyStoreBackend(Calls calls) {
        this.calls = calls;
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> RuntimeException sneaky(Throwable t) throws T {
        throw (T) t;
    }

    private Object go(String method, Object... args) {
        try {
            return calls.call(method, args);
        } catch (Throwable t) {
            throw KeyStoreBackend.<RuntimeException>sneaky(t);
        }
    }

    @SuppressWarnings("unchecked")
    public scala.Option<java.util.Map<String, String>> getSecretMap(String secretName) {
        return (scala.Option<java.util.Map<String, String>>) go("getSecretMap", secretName);
    }

    @SuppressWarnings("unchecked")
    public scala.util.Try<scala.Option<java.util.Map<String, String>>> tryGetSecretMap(String secretName) {
        return (scala.util.Try<scala.Option<java.util.Map<String, String>>>) go("tryGetSecretMap", secretName);
    }

    @SuppressWarnings("unchecked")
    public scala.collection.immutable.List<String> listSecrets(String path) {
        return (scala.collection.immutable.List<String>) go("listSecrets", path);
    }

    public void writeSecret(String secretName, java.util.Map<String, Object> data) {
        go("writeSecret", secretName, data);
    }

    public void deleteSecret(String secretName) {
        go("deleteSecret", secretName);
    }

    @SuppressWarnings("rawtypes")
    public scala.util.Try tryGetSecretMapVersioned(String secretName) {
        return (scala.util.Try) go("tryGetSecretMapVersioned", secretName);
    }

    @SuppressWarnings("rawtypes")
    public void writeSecretCas(String secretName, java.util.Map data, long version) {
        go("writeSecretCas", secretName, data, version);
    }

    @SuppressWarnings("rawtypes")
    public void writeSecretCas(String secretName, java.util.Map data, Long version) {
        go("writeSecretCas", secretName, data, version);
    }

    @SuppressWarnings("rawtypes")
    public void writeSecretCas(String secretName, scala.collection.immutable.Map data, long version) {
        go("writeSecretCas", secretName, data, version);
    }

    @SuppressWarnings("rawtypes")
    public void writeSecretCas(String secretName, scala.collection.immutable.Map data, Long version) {
        go("writeSecretCas", secretName, data, version);
    }
}
