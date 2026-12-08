package io.modularmonolith.common.web;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Spec 5.1: a field missing from a request body takes its default (0, false, the empty UUID) and is then validated,
 * while an explicit null for a number, boolean or UUID is unreadable. Jackson cannot tell the two apart for record
 * components, so this fills in the missing value-type fields before binding; explicit nulls still fail.
 */
@ControllerAdvice
public final class MissingFieldDefaults extends RequestBodyAdviceAdapter {
    private static final String EMPTY_UUID = new UUID(0L, 0L).toString();

    private final ObjectMapper mapper;

    public MissingFieldDefaults(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public boolean supports(MethodParameter parameter, Type targetType,
            Class<? extends HttpMessageConverter<?>> converterType) {
        return targetType instanceof Class<?> type && type.isRecord();
    }

    @Override
    public HttpInputMessage beforeBodyRead(HttpInputMessage input, MethodParameter parameter, Type targetType,
            Class<? extends HttpMessageConverter<?>> converterType) throws IOException {
        byte[] body = input.getBody().readAllBytes();
        JsonNode tree;
        try {
            tree = mapper.readTree(body);
        } catch (JacksonException malformed) {
            return replay(input.getHeaders(), body);
        }
        if (tree instanceof ObjectNode object) {
            fillDefaults(object, (Class<?>) targetType);
            body = mapper.writeValueAsBytes(object);
        }
        return replay(input.getHeaders(), body);
    }

    static void fillDefaults(ObjectNode object, Class<?> recordType) {
        for (RecordComponent component : recordType.getRecordComponents()) {
            String name = component.getName();
            boolean present = object.propertyNames().stream().anyMatch(name::equalsIgnoreCase);
            Class<?> type = component.getType();
            if (!present) {
                if (type == int.class || type == long.class) {
                    object.put(name, 0);
                } else if (type == boolean.class) {
                    object.put(name, false);
                } else if (type == BigDecimal.class) {
                    object.put(name, BigDecimal.ZERO);
                } else if (type == UUID.class) {
                    object.put(name, EMPTY_UUID);
                }
                continue;
            }
            Class<?> itemType = listItemType(component);
            JsonNode value = object.get(name);
            if (itemType != null && itemType.isRecord() && value != null && value.isArray()) {
                for (JsonNode item : value) {
                    if (item instanceof ObjectNode itemObject) {
                        fillDefaults(itemObject, itemType);
                    }
                }
            }
        }
    }

    private static Class<?> listItemType(RecordComponent component) {
        if (List.class.isAssignableFrom(component.getType())
                && component.getGenericType() instanceof ParameterizedType generic
                && generic.getActualTypeArguments()[0] instanceof Class<?> item) {
            return item;
        }
        return null;
    }

    private static HttpInputMessage replay(HttpHeaders headers, byte[] body) {
        return new HttpInputMessage() {
            @Override
            public InputStream getBody() {
                return new ByteArrayInputStream(body);
            }

            @Override
            public HttpHeaders getHeaders() {
                return headers;
            }
        };
    }
}
