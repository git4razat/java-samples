package sample2026.walmart.validation.engine;

import sample2026.walmart.validation.intf.NotBlank;
import sample2026.walmart.validation.intf.Range;
import sample2026.walmart.validation.intf.RuleHandler;

import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.util.*;

public class CustomValidatorEngine {
    private final Map<Class<? extends Annotation>, RuleHandler<?>> handlers = new HashMap<>();

    public CustomValidatorEngine() {
        // Register built-in rules
        register(NotBlank.class, new RuleHandler<NotBlank>() {
            @Override
            public boolean isValid(Object val, NotBlank ann) {
                if (!(val instanceof String)) {
                    return false;
                }
                String s = (String) val;
                return !s.trim().isEmpty();
            }
        });

        register(Range.class, new RuleHandler<Range>() {
            @Override
            public boolean isValid(Object val, Range ann) {
                if (!(val instanceof Number)) {
                    return false;
                }
                Number n = (Number) val;
                double d = n.doubleValue();
                return d >= ann.min() && d <= ann.max();
            }
        });
    }

    public <A extends Annotation> void register(Class<A> annotationType, RuleHandler<A> handler) {
        handlers.put(annotationType, handler);
    }

    @SuppressWarnings("unchecked")
    public List<String> validate(Object target) {
        List<String> errors = new ArrayList<>();
        if (target == null) {
            return Collections.singletonList("Target object cannot be null");
        }

        for (Field field : target.getClass().getDeclaredFields()) {
            field.setAccessible(true);
            try {
                Object value = field.get(target);
                for (Annotation annotation : field.getAnnotations()) {
                    RuleHandler<Annotation> handler = (RuleHandler<Annotation>) handlers.get(annotation.annotationType());
                    if (handler != null && !handler.isValid(value, annotation)) {
                        String msg = (String) annotation.annotationType().getMethod("message").invoke(annotation);
                        errors.add(field.getName() + ": " + msg);
                    }
                }
            } catch (Exception e) {
                throw new RuntimeException("Validation reflection error on field: " + field.getName(), e);
            }
        }
        return errors;
    }
}