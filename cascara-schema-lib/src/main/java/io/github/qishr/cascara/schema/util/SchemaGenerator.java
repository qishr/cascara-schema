// # License & Terms
//
// This file is part of **Cascara**.
//
// **Cascara** is free software: you can redistribute it and/or modify
// it under the terms of the GNU General Public License as published by
// the Free Software Foundation, either version 3 of the License, or
// (at your option) any later version.
//
// This program is distributed in the hope that it will be useful,
// but WITHOUT ANY WARRANTY; without even the implied warranty of
// MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
// GNU General Public License for more details.
//
// You should have received a copy of the GNU General Public License
// along with this program. If not, see <https://www.gnu.org/licenses/>.
//
// ---
//
// ## Special Runtime Exception
//
// As a special exception, the copyright holders of this library give you
// permission to link this library with independent modules to produce an
// executable, regardless of the license terms of these independent modules,
// and to copy and distribute the resulting executable under terms of your
// choice, provided that you also meet, for each linked independent module,
// the terms and conditions of the license of that module.
//
// An independent module is a module which is not derived from or based on
// this library. If you modify this library, you may extend this exception
// to your version of the library, but you are not obligated to do so. If
// you do not wish to do so, delete this exception statement from your
// version.

package io.github.qishr.cascara.schema.util;

import java.lang.reflect.Field;
import java.lang.reflect.InaccessibleObjectException;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.net.URI;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.github.qishr.cascara.common.annotation.DataIgnore;
import io.github.qishr.cascara.common.annotation.SchemaDefinition;
import io.github.qishr.cascara.common.annotation.SchemaID;
import io.github.qishr.cascara.common.annotation.SchemaProperty;
import io.github.qishr.cascara.common.lang.ast.MapAstNode;
import io.github.qishr.cascara.common.lang.generic.GenericAstMap;
import io.github.qishr.cascara.common.lang.generic.GenericAstScalar;
import io.github.qishr.cascara.common.lang.generic.GenericAstSequence;
import io.github.qishr.cascara.common.property.Property;
import io.github.qishr.cascara.common.service.CapabilityQueries;
import io.github.qishr.cascara.common.service.SPL;
import io.github.qishr.cascara.common.service.SPL.ProviderProperty;
import io.github.qishr.cascara.common.service.ServiceMetadata;
import io.github.qishr.cascara.common.trackable.property.TrackableProperty;
import io.github.qishr.cascara.common.type.PrimitiveType;
import io.github.qishr.cascara.common.type.ScalarDescriptor;
import io.github.qishr.cascara.common.type.TypeDescriptor;
import io.github.qishr.cascara.common.type.TypeDescriptorFactory;
import io.github.qishr.cascara.common.util.ReflectionUtils;
import io.github.qishr.cascara.schema.constraint.FormatConstraint;
import io.github.qishr.cascara.schema.constraint.NumberConstraint;
import io.github.qishr.cascara.schema.constraint.ReadOnly;
import io.github.qishr.cascara.schema.constraint.StringConstraint;
import io.github.qishr.cascara.schema.diagnostic.SchemaMessage;
import io.github.qishr.cascara.schema.diagnostic.SchemaException;
import io.github.qishr.cascara.schema.internal.SchemaUtils;

public final class SchemaGenerator {

    private static final TypeDescriptorFactory FACTORY = new TypeDescriptorFactory();

    private static final String FX_OBJECT_PROPERTY_CLASS = "javafx.beans.property.ObjectProperty";
    private static final String PROPERTY_CLASS = Property.class.getName();
    private static final String TRACKABLE_PROPERTY_CLASS = TrackableProperty.class.getName();

    // TODO: These should be able to be overridden by the caller
    public static final String TITLE_KEY = "x-i18n-title";
    public static final String DESCRIPTION_KEY = "x-i18n-description";
    public static final String ENUM_KEY = "x-i18n-enum";
    public static final String X_CLASS_NAME = "x-class-name";
    public static final String X_MODULE_NAME = "x-module-name";
    public static final String X_MAVEN_ARTIFACT = "x-maven-artifact";

    private final Set<Class<?>> processingStack = new HashSet<>();
    private final Map<Class<?>, GenericAstMap> definitions = new LinkedHashMap<>();
    private final Set<TypeAnalyzer> typeAnalyzers = new HashSet<>();
    private final Map<Class<?>,TypeDescriptor<?>> typeDescriptorsByJvmType = new HashMap<>();
    private final Map<String,ScalarDescriptor<?>> typeDescriptorsByFormat = new HashMap<>();

    private boolean multiClassDocument = false;
    private GenericAstMap definitionsContainer;
    private String definitionsLocation = "#/" + SchemaKeyword.DEFS.asString();

    private URI originUri;

    public void registerTypeAnalyzer(TypeAnalyzer ta) {
        typeAnalyzers.add(ta);
    }

    public void registerTypeDescriptor(TypeDescriptor<?> typeDescriptor) {
        typeDescriptorsByJvmType.put(typeDescriptor.getJvmType(), typeDescriptor);
        if (typeDescriptor instanceof ScalarDescriptor sd) {
            typeDescriptorsByFormat.put(sd.getFormat(), sd);
        }
    }

    public GenericAstMap generate(Object template) {
        return generate(null, null, null, template);
    }

    /// Generates a schema for a class.
    /// If the class is annotated with @SchemaDefinition, the name and description
    /// specified there is used in the generated schema.
    /// Fields must be annotated with @SchemaProperty to be included in the
    /// generated schema.
    public GenericAstMap generate(Class<?> clazz) {
        return generate(null, null, clazz, null);
    }

    public GenericAstMap generate(GenericAstMap parentDoc, Class<?> clazz) {
        return generate(parentDoc, null, clazz, null);
    }

    public GenericAstMap generate(MapAstNode<?,?,?> parentDoc, String fragment, Class<?> clazz) {
        return generate(parentDoc, fragment, clazz, null);
    }

    public GenericAstMap generate(MapAstNode<?,?,?> parentDoc, String fragment, Class<?> clazz, Object template) {
        processingStack.clear();
        definitions.clear();
        multiClassDocument = false;
        GenericAstMap schemaRoot = generateInternal(parentDoc, fragment, clazz, template);
        return schemaRoot;
    }

    public Set<Class<?>> getReferencedClasses(Class<?> clazz) {
        return ReflectionUtils.getReferencedClasses(clazz, c -> {

            // Exclude standard scalar types
            if (PrimitiveType.of(c).isScalar()) {
                return true;
            }

            // Exclude lists and maps
            if (isList(c) || isMap(c)) {
                return true;
            }

            // Exclude properties
            String className = c.getName();
            if (className.equals(FX_OBJECT_PROPERTY_CLASS) ||
                className.equals(TRACKABLE_PROPERTY_CLASS) ||
                className.equals(PROPERTY_CLASS)
            ) {
                return true;
            }

            // Exclude types with a TypeCOnverter and types without @SchemaDefinition
            List<ServiceMetadata> typeConverters = getTypeConverters(c);
            if (typeConverters.isEmpty()) {
                if (c.isAnnotationPresent(SchemaDefinition.class)) {
                    return false;
                }
            }
            return true;
        });
    }

    //
    //
    //

    private List<ServiceMetadata> getTypeConverters(Class<?> type){
        SPL rootLayer = SPL.getRoot();
        List<ServiceMetadata> typeConverters = rootLayer.getProviders(
            TypeDescriptor.class,
            CapabilityQueries.allOf(
                CapabilityQueries.hasExactValue(ProviderProperty.JVM_TYPE.asString(), type.getName())
            )
        );
        return typeConverters;
    }

    private GenericAstMap generateInternal(MapAstNode<?,?,?> parentDoc, String fragment, Class<?> clazz, Object template) {
        if (parentDoc != null) {
            multiClassDocument = true;
            String id = parentDoc.getString(SchemaKeyword.ID.asString());
            if (id != null) {
                originUri = URI.create(id);
            }

            // If no location is specified for storing class definitions, use the default
            if (fragment == null) {
                fragment = definitionsLocation;
            }

            // The caller must create the definitions container as we don't know
            // what concrete implementation it should be.
            if (SchemaUtils.resolveFragment(parentDoc, fragment) instanceof GenericAstMap map) {
                definitionsContainer = map;
            } else {
                throw new SchemaException(originUri, fragment, SchemaMessage.NOT_OBJECT);
            }
        }

        GenericAstMap classRoot = generateClassRoot(clazz, template, multiClassDocument);

        if (multiClassDocument) {
            for (Map.Entry<Class<?>, GenericAstMap> e : definitions.entrySet()) {
                String defName = e.getKey().getSimpleName();
                definitionsContainer.put(defName, e.getValue());
            }
            definitionsContainer.put(clazz.getSimpleName(), classRoot);
        } else {
            if (!definitions.isEmpty()) {
                GenericAstMap defsNode = new GenericAstMap();
                for (Map.Entry<Class<?>, GenericAstMap> e : definitions.entrySet()) {
                    String defName = e.getKey().getSimpleName();
                    defsNode.put(defName, e.getValue());
                }
                classRoot.put(SchemaKeyword.DEFS.asString(), defsNode);
            }
        }
        return classRoot;
    }

    private GenericAstMap generateClassRoot(Class<?> clazz, Object template, boolean multiClassDocument) {
        if (clazz == null) {
            clazz = template.getClass();
        }
        GenericAstMap root = new GenericAstMap();

        if (!multiClassDocument) {
            String id = getSchemaId(clazz);
            root.put(SchemaKeyword.ID.asString(), id);
        }

        fillObjectMetadata(clazz, root);
        root.put(SchemaKeyword.TYPE.asString(), createScalar(PrimitiveType.OBJECT.asString()));

        GenericAstMap properties = new GenericAstMap();
        root.put(SchemaKeyword.PROPERTIES.asString(), properties);

        if (template == null) {
            template = instantiate(clazz);
        }
        boolean isSchemaDefinition = clazz.isAnnotationPresent(SchemaDefinition.class);
        for (Field field : getAllFields(clazz)) {
            if (isStaticSchemaField(field)) {
                continue;
            }
            if (shouldInclude(field, isSchemaDefinition)) {
                properties.put(ReflectionUtils.getEffectiveName(field), createFieldNode(field, template));
            }
        }

        return root;
    }

    private void fillObjectMetadata(Class<?> clazz, GenericAstMap root) {
        if (clazz.isAnnotationPresent(SchemaDefinition.class)) {
            SchemaDefinition definition = clazz.getAnnotation(SchemaDefinition.class);

            String title = definition.title().isEmpty()
                ? clazz.getSimpleName()
                : definition.title();

            root.put(SchemaKeyword.TITLE.asString(), title);

            if (!definition.description().isEmpty()) {
                root.put(SchemaKeyword.DESCRIPTION.asString(), definition.description());
            }


            // cascara://organizer/CASC-00028C57
            // TODO: names of title key and description key need
            // to be user-overridable
            if (!definition.titleKey().isEmpty()) {
                root.put(TITLE_KEY, createScalar(definition.titleKey()));
            }
            if (!definition.descriptionKey().isEmpty()) {
                root.put(DESCRIPTION_KEY, createScalar(definition.descriptionKey()));
            }

            if (!definition.contentMediaType().isEmpty()) {
                root.put(SchemaKeyword.CONTENT_MEDIA_TYPE.asString(), createScalar(definition.contentMediaType()));
            }

            root.put(X_CLASS_NAME, clazz.getTypeName());

            if (clazz.getModule().isNamed()) {
                root.put(X_MODULE_NAME, createScalar(clazz.getModule().getName()));
            }

            applyTypeAnalysis(clazz, root);
        } else {
            root.put(SchemaKeyword.TITLE.asString(), clazz.getSimpleName());
            root.put(SchemaKeyword.DESCRIPTION.asString(), clazz.getTypeName());
        }
    }

    private GenericAstMap createFieldNode(Field field, Object template) {
        GenericAstMap node = new GenericAstMap();
        SchemaProperty sf = field.getAnnotation(SchemaProperty.class);

        if (sf != null) {
            if (!sf.title().isEmpty()) {
                node.put(SchemaKeyword.TITLE.asString(), createScalar(sf.title()));
            }

            if (!sf.description().isEmpty()) {
                node.put(SchemaKeyword.DESCRIPTION.asString(), createScalar(sf.description()));
            }

            // cascara://organizer/CASC-00028C57
            // TODO: names of title key and description key need
            // to be user-overridable
            if (!sf.titleKey().isEmpty()) {
                node.put(TITLE_KEY, createScalar(sf.titleKey()));
            }
            if (!sf.descriptionKey().isEmpty()) {
                node.put(DESCRIPTION_KEY, createScalar(sf.descriptionKey()));
            }
            if (!sf.enumKey().isEmpty()) {
                node.put(ENUM_KEY, createScalar(sf.enumKey()));
            }
            if (!sf.contentMediaType().isEmpty()) {
                node.put(SchemaKeyword.CONTENT_MEDIA_TYPE.asString(), createScalar(sf.contentMediaType()));
            }
        }

        // if (field.isAnnotationPresent(ContentMediaType.class)) {
        //     ContentMediaType mediaType = field.getAnnotation(ContentMediaType.class);
        //     node.put(SchemaKeyword.CONTENT_MEDIA_TYPE.asString(), createScalar(mediaType.value()));
        // }

        appendDefaultValue(node, field, template);

        Class<?> type = extractFieldClass(field);

        applyTypeAnalysis(field, node);
        String analyzedType = node.getString(SchemaKeyword.TYPE.asString());

        if (PrimitiveType.of(type).isScalar() || (analyzedType != null &&
            !PrimitiveType.ARRAY.asString().equals(analyzedType) && !PrimitiveType.OBJECT.asString().equals(analyzedType))
        ) {
            fillTypeInfo(node, type, field);
        }
        else if (isList(type)) {
            Class<?> elementType = getListElementType(field);
            node.put(SchemaKeyword.TYPE.asString(), createScalar(PrimitiveType.ARRAY.asString()));
            node.put(SchemaKeyword.ITEMS.asString(), createItemsNode(elementType, field));
        } else {
            // If there is a type descriptor, use it.
            // If there isn't, then use a $ref
            List<ServiceMetadata> typeConverters = getTypeConverters(type);

            if (typeConverters.isEmpty()) {
                if (isExternalEntityType(type)) {
                    // External entity -> external $ref
                    applyExternalRef(node, type, field);
                }
                if (type.isArray()) {
                    Class<?> elementType = type.componentType();
                    node.put(SchemaKeyword.TYPE.asString(), createScalar(PrimitiveType.ARRAY.asString()));
                    node.put(SchemaKeyword.ITEMS.asString(), createItemsNode(elementType, field));
                }
                else {
                    // Embedded/value object -> internal definition + $ref
                    applyInternalRef(node, type);
                }
            } else {
                TypeDescriptor<?> typeDescriptor = getTypeDescriptor(type);
                if (typeDescriptor instanceof ScalarDescriptor<?> descriptor) {
                    descriptor.populateSchema(node);
                }
            }
        }

        applyConstraints(node, field);
        return node;
    }

    /// If the field is a JavaFX ObjectProperty, a Property, or a TrackableProperty,
    /// use the parameter type, otherwise use the field's declared type
    private static Class<?> extractFieldClass(Field field) {
        if (field.getGenericType() instanceof ParameterizedType paramaterizedType) {
            Type type = paramaterizedType.getRawType();
            String typeName = type.getTypeName();
            Type[] paramTypes = paramaterizedType.getActualTypeArguments();

            if (paramTypes.length == 1 && typeName.equals(FX_OBJECT_PROPERTY_CLASS)) {
                Type paramType = paramTypes[0];
                if (paramType instanceof Class clazz) {
                    return clazz;
                }
            }

            if (paramTypes.length == 1 && typeName.equals(PROPERTY_CLASS)) {
                Type paramType = paramTypes[0];
                if (paramType instanceof Class clazz) {
                    return clazz;
                }
            }

            // TODO: Subclasses of TrackableProperty
            if (paramTypes.length == 1 && typeName.equals(TRACKABLE_PROPERTY_CLASS)) {
                Type paramType = paramTypes[0];
                if (paramType instanceof Class clazz) {
                    return clazz;
                }
            }
        }
        return field.getType();
    }

    private GenericAstMap createItemsNode(Class<?> elementType, Field field) {
        GenericAstMap items = new GenericAstMap();

        if (PrimitiveType.of(elementType).isScalar() || elementType.isArray() || elementType == Object.class) {
            fillTypeInfo(items, elementType, field);
        } else if (isExternalEntityType(elementType)) {
            applyExternalRef(items, elementType, field);
        } else {
            applyInternalRef(items, elementType);
        }

        return items;
    }

    private void applyTypeAnalysis(Field field, GenericAstMap targetAst) {
        for (TypeAnalyzer ta : typeAnalyzers) {
            ta.analyze(field, targetAst);
            ta.analyze(field.getType(), targetAst);
        }
    }

    // TODO: This might not work with ObjectProperty fields
    private void applyTypeAnalysis(Class<?> clazz, GenericAstMap targetAst) {
        for (TypeAnalyzer ta : typeAnalyzers) {
            ta.analyze(clazz, targetAst);
        }
    }

    private void applyExternalRef(GenericAstMap node, Class<?> target, Field field) {
        CascaraSchemaUri schemaUri = CascaraSchemaUri.of(target);
        String schemaUriString = schemaUri.toUri().toString();
        node.put(SchemaKeyword.REF.asString(), createScalar(schemaUriString));
    }

    private void applyInternalRef(GenericAstMap node, Class<?> target) {
        ensureDefinition(target);
        node.put(SchemaKeyword.REF.asString(), createScalar(definitionsLocation + "/" + target.getSimpleName()));
    }

    private void ensureDefinition(Class<?> clazz) {
        if (definitions.containsKey(clazz)) return;
        if (processingStack.contains(clazz)) return;

        processingStack.add(clazz);
        try {
            GenericAstMap def = new GenericAstMap();
            def.put(SchemaKeyword.TYPE.asString(), createScalar(PrimitiveType.OBJECT.asString()));

            fillObjectMetadata(clazz, def);

            GenericAstMap properties = new GenericAstMap();

            def.put(SchemaKeyword.PROPERTIES.asString(), properties);

            Object template = instantiate(clazz);

            boolean isSchemaDefinition = clazz.isAnnotationPresent(SchemaDefinition.class);
            for (Field field : getAllFields(clazz)) {
                if (shouldInclude(field, isSchemaDefinition)) {
                    properties.put(ReflectionUtils.getEffectiveName(field), createFieldNode(field, template));
                }
            }

            definitions.put(clazz, def);
        } finally {
            processingStack.remove(clazz);
        }
    }

    private void fillTypeInfo(GenericAstMap node, Class<?> type, Field field) {
        if (type == boolean.class || type == Boolean.class) {
            node.put(SchemaKeyword.TYPE.asString(), createScalar(PrimitiveType.BOOLEAN.asString()));
        } else if (type == int.class || type == Integer.class
            || type == long.class || type == Long.class) {
            node.put(SchemaKeyword.TYPE.asString(), createScalar(PrimitiveType.INTEGER.asString()));
        } else if (type == double.class || type == Double.class
            || type == float.class || type == Float.class) {
            node.put(SchemaKeyword.TYPE.asString(), createScalar(PrimitiveType.NUMBER.asString()));
        } else if (type == String.class || type.isEnum()) {
            node.put(SchemaKeyword.TYPE.asString(), createScalar(PrimitiveType.STRING.asString()));
        } else if (type == Object.class) {
            node.put(SchemaKeyword.TYPE.asString(), createScalar(PrimitiveType.OBJECT.asString()));
        } else if (type.isArray()) {
            node.put(SchemaKeyword.TYPE.asString(), createScalar(PrimitiveType.ARRAY.asString()));
        }

        applyConstraints(node, field);
    }

    private void applyConstraints(GenericAstMap node, Field field) {
        if (field.isAnnotationPresent(StringConstraint.class)) {
            StringConstraint constraint = field.getAnnotation(StringConstraint.class);

            if (constraint.options().length > 0) {
                GenericAstSequence enumNode = new GenericAstSequence();
                for (String opt : constraint.options()) {
                    enumNode.add(createScalar(opt));
                }
                node.put(SchemaKeyword.ENUM.asString(), enumNode);
            }
            if (constraint.minLength() > -1) {
                node.put(SchemaKeyword.MIN_LENGTH.asString(), createScalar(constraint.minLength()));
            }
            if (constraint.maxLength() > -1) {
                node.put(SchemaKeyword.MAX_LENGTH.asString(), createScalar(constraint.maxLength()));
            }
            // TODO: pattern, regex rule
        }

        if (field.isAnnotationPresent(FormatConstraint.class)) {
            FormatConstraint format = field.getAnnotation(FormatConstraint.class);
            node.put(SchemaKeyword.FORMAT.asString(), createScalar(format.value()));
        }

        if (field.isAnnotationPresent(ReadOnly.class)) {
            node.put(SchemaKeyword.READ_ONLY.asString(), createScalar(true));
        }

        if (field.isAnnotationPresent(NumberConstraint.class)) {
            NumberConstraint constraint = field.getAnnotation(NumberConstraint.class);
            if (constraint.min() != Double.NEGATIVE_INFINITY) {
                node.put(SchemaKeyword.MINIMUM.asString(), createScalar(constraint.min()));
            }
            if (constraint.max() != Double.POSITIVE_INFINITY) {
                node.put(SchemaKeyword.MAXIMUM.asString(), createScalar(constraint.max()));
            }
        }
    }

    private void appendDefaultValue(GenericAstMap node, Field field, Object instance) {
        if (instance == null) return;
        try {
            field.setAccessible(true);
            Object value = field.get(instance);
            if (value != null && !(value instanceof List)) {
                node.put(SchemaKeyword.DEFAULT.asString(), createScalar(value));
            }
        } catch (IllegalAccessException | java.lang.reflect.InaccessibleObjectException ignored) {}
    }

    //
    //
    //

    private Object instantiate(Class<?> clazz) {
        try {
            return ReflectionUtils.createInstance(clazz);
        } catch (Exception e) {
            return null;
        }
    }

    private GenericAstScalar createScalar(Object value) {
        return new GenericAstScalar(value);
    }

    private static boolean shouldInclude(Field field, boolean isSchemaDefinition) {
        // If the class is annotated with @SchemaDefinition, include only fields
        // that are annotated with @SchemaProperty
        if (isSchemaDefinition) {
            if (field.isAnnotationPresent(SchemaProperty.class)) {
                return true;
            } else {
                return false;
            }
        }

        // Otherwise include any field that doesn't have @DataIgnore and isn't
        // static or transient.

        if (field.isAnnotationPresent(DataIgnore.class)) return false;

        int fieldModifiers = field.getModifiers();

        // TODO: AbstractSerializer and SchemaGenerator have this in common.
        // Perhaps it's time to move it to ReflectionUtils...
        if (Modifier.isTransient(fieldModifiers)) {
            return false;
        }

        if (Modifier.isStatic(fieldModifiers)) {
            return false;
        }

        // The schema URI is obtained via getSchemaId() which doesn't call this
        // method, so we can ignore that field here.

        return true;
    }

    private static boolean isStaticSchemaField(Field field) {
        return Modifier.isStatic(field.getModifiers()) &&
            field.isAnnotationPresent(SchemaID.class);
    }

    private String getSchemaId(Class<?> clazz) {
        String id = null;
        for (Field field : getAllFields(clazz)) {
            if (isStaticSchemaField(field)) {
                Object value;
                try {
                    value = field.get(null);
                    if (value instanceof String s) {
                        id = s;
                    }
                } catch (IllegalArgumentException e) {
                } catch (IllegalAccessException e) {
                } catch (InaccessibleObjectException e) {
                }
            }
        }
        if (id == null) {
            id = CascaraSchemaUri.of(clazz).toString();
        }
        return id;
    }

    private static List<Field> getAllFields(Class<?> clazz) {
        if (SchematicObject.class.isAssignableFrom(clazz)) {
            // TODO: Only annotated fiels?
            return ReflectionUtils.getFields(clazz,
                null,
                superClass -> superClass != SchematicObject.class
            );
        }
        return ReflectionUtils.getAllFields(clazz);
    }

    private static boolean isList(Class<?> type) {
        return ReflectionUtils.canAssign(type, List.class);
    }

    private static boolean isMap(Class<?> type) {
        return ReflectionUtils.canAssign(type, Map.class);
    }

    private Class<?> getListElementType(Field field) {
        Type generic = field.getGenericType();

        if (generic instanceof ParameterizedType pt) {
            Type arg = pt.getActualTypeArguments()[0];

            if (arg instanceof Class<?> cls) {
                return cls;
            }

            if (arg instanceof ParameterizedType p2 && p2.getRawType() instanceof Class<?> cls2) {
                return cls2;
            }
        }

        throw new IllegalStateException(
            "List field " + field.getName() +
            " in " + field.getDeclaringClass().getName() +
            " must declare a concrete generic type"
        );
    }

    private boolean isExternalEntityType(Class<?> type) {
        if (multiClassDocument) {
            return false;
        }
        // Heuristic: entities with their own schema documents
        return type.isAnnotationPresent(SchemaDefinition.class);
    }

    private TypeDescriptor<?> getTypeDescriptor(Class<?> jvmType) {
        // 1. First check if one has been registered locally
        if (typeDescriptorsByJvmType.containsKey(jvmType)) {
            return typeDescriptorsByJvmType.get(jvmType);
        }

        // 2. Use service provider layer to get one
        TypeDescriptor<?> descriptor = FACTORY.createTypeDescriptor(jvmType);
        typeDescriptorsByJvmType.put(jvmType, descriptor);
        return descriptor;
    }
}
