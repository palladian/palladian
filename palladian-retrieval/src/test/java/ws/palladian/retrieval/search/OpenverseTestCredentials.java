package ws.palladian.retrieval.search;

import ws.palladian.helper.ConfigHolder;
import ws.palladian.retrieval.search.images.OpenverseImageSearcher;

/**
 * Openverse credentials for the live tests, where there are any.
 *
 * <p>
 * Anonymous requests are limited to 20 per minute and 200 per day <i>per IP</i> -- a budget shared with everyone else
 * behind the same egress address, which on a CI runner is a crowd, so the tests regularly found it already spent.
 * Registered credentials raise that to 100 per minute and 10,000 per day and make the tests dependable there.
 *
 * <p>
 * The environment is consulted first, which is how CI passes the credentials in, then {@code palladian.properties}.
 * When neither has them, both getters return <code>null</code>, which the searchers take as "search anonymously" --
 * so a checkout without credentials behaves exactly as it did before.
 *
 * @author David Urbansky
 */
public final class OpenverseTestCredentials {

    /** Environment variable holding the client ID, set from a repository secret in CI. */
    public static final String ENV_CLIENT_ID = "OPENVERSE_CLIENT_ID";

    /** Environment variable holding the client secret, set from a repository secret in CI. */
    public static final String ENV_CLIENT_SECRET = "OPENVERSE_CLIENT_SECRET";

    private OpenverseTestCredentials() {
        // helper class, no instances
    }

    /** @return The Openverse client ID, or <code>null</code> to search anonymously. */
    public static String clientId() {
        return resolve(ENV_CLIENT_ID, OpenverseImageSearcher.CONFIG_CLIENT_ID);
    }

    /** @return The Openverse client secret, or <code>null</code> to search anonymously. */
    public static String clientSecret() {
        return resolve(ENV_CLIENT_SECRET, OpenverseImageSearcher.CONFIG_CLIENT_SECRET);
    }

    private static String resolve(String environmentVariable, String configKey) {
        var fromEnvironment = System.getenv(environmentVariable);
        if (fromEnvironment != null && !fromEnvironment.isBlank()) {
            return fromEnvironment;
        }
        var fromConfig = ConfigHolder.getInstance().getConfig().getString(configKey, null);
        return fromConfig != null && !fromConfig.isBlank() ? fromConfig : null;
    }
}
