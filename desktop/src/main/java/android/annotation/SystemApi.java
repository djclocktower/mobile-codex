package android.annotation;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

/** Present only so Android's org.json sources compile unmodified. */
@Retention(RetentionPolicy.SOURCE)
public @interface SystemApi {
    enum Client { PRIVILEGED_APPS, MODULE_LIBRARIES, SYSTEM_SERVER }
    Client client() default Client.PRIVILEGED_APPS;
}
