package sample2026.walmart.validation.intf;

import java.lang.annotation.Annotation;

@FunctionalInterface
public interface RuleHandler<A extends Annotation> {
    boolean isValid(Object fieldValue, A annotation);
}

