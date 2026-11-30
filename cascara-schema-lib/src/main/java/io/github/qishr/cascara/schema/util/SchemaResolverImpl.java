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

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import io.github.qishr.cascara.common.annotation.NonNull;
import io.github.qishr.cascara.common.annotation.Nullable;
import io.github.qishr.cascara.common.annotation.SchemaDefinition;
import io.github.qishr.cascara.common.annotation.SchemaID;
import io.github.qishr.cascara.common.annotation.SingletonInitializer;
import io.github.qishr.cascara.common.content.ResourceContent;
import io.github.qishr.cascara.common.content.type.ContentTypeRegistry;
import io.github.qishr.cascara.common.i18n.exception.LocalizableIOException;
import io.github.qishr.cascara.common.exception.UnexpectedNullValueException;
import io.github.qishr.cascara.common.io.ContentLoader;
import io.github.qishr.cascara.common.io.IOUtils;
import io.github.qishr.cascara.common.lang.ast.AstNode;
import io.github.qishr.cascara.common.lang.ast.MapAstNode;
import io.github.qishr.cascara.common.lang.ast.SequenceAstNode;
import io.github.qishr.cascara.common.lang.processor.AstParser;
import io.github.qishr.cascara.common.lang.processor.ProcessorFactory;
import io.github.qishr.cascara.common.service.ServiceException;
import io.github.qishr.cascara.common.util.Classes;
import io.github.qishr.cascara.common.util.UriScheme;
import io.github.qishr.cascara.lang.json.processor.JsonAstParser;
import io.github.qishr.cascara.schema.diagnostic.SchemaMessage;
import io.github.qishr.cascara.schema.diagnostic.SchemaException;
import io.github.qishr.cascara.schema.internal.SchemaUtils;
import io.github.qishr.cascara.schema.structure.ArraySchemaNode;
import io.github.qishr.cascara.schema.structure.LazySchemaNode;
import io.github.qishr.cascara.schema.structure.ObjectSchemaNode;
import io.github.qishr.cascara.schema.structure.SchemaNode;
import io.github.qishr.cascara.schema.util.CascaraSchemaUri.Lifecycle;

public class SchemaResolverImpl implements SchemaResolver {
    private ContentLoader contentLoaderService;

    private static final Map<URI,ResourceContent> metaSchemaResources = new HashMap<>();

    private Map<URI, SchemaNode> schemaNodeCache = new HashMap<>();
    private Map<URI, Schema> schemaDocCache = new HashMap<>();

    private ThreadLocal<DynamicScope> currentScope = new ThreadLocal<>();

    private SchemaStore schemaStore;

    // TODO: Thread safety
    private static boolean initializing = false;

    private SchemaResolverImpl() {}

    @SingletonInitializer
    private void init() {
        if (!initializing) {
            initializing = true;

            schemaNodeCache = new HashMap<>();
            schemaDocCache = new HashMap<>();
            currentScope = new ThreadLocal<>();

            this.contentLoaderService = new SchemaContentLoader();
            this.schemaStore = SchemaStore.instance();
            loadBuiltInMetaSchemas();
            generateSchemaForClass(ContentTypeRegistry.class, null);
            initializing = false;
        }
    }

    /// Returns the `Schema` indicated by the given `URI`.
    /// If the `Schema` is cached, it will be retrieved from the cache,
    /// otherwise it will be compiled and returned.
    public Schema getSchema(URI uri) throws SchemaException {
        Schema schema = schemaDocCache.get(uri);
        if (schema != null) return schema;

        if (!initializing) {
            Class<?> definingClass = getDefiningClass(uri);
            if (definingClass != null) {
                return getSchemaForClass(definingClass, null, false);
            }

            ResourceContent content = null;
            if (UriScheme.of(uri) == UriScheme.CASCARA) {
                CascaraSchemaUri schemaUri = CascaraSchemaUri.of(uri);
                if (schemaUri.getLifecycle() != Lifecycle.DYNAMIC) {
                    content = schemaStore.get(schemaUri);
                    AstNode doc = parseContent(content);
                    SchemaCompiler compiler = new SchemaCompiler(this);
                    return compiler.compile(doc, uri);
                } else {
                    // TODO: Get class from schemaUri and generate schema
                    throw new SchemaException(SchemaMessage.RESOLUTION_FAILED, uri);
                }
            }
        }
        try {
            ResourceContent content = contentLoaderService.getContent(uri);

            AstNode doc = parseContent(content);
            SchemaCompiler compiler = new SchemaCompiler(this);
            return compiler.compile(doc, uri);

        } catch (LocalizableIOException e) {
            throw new SchemaException(e);
        } catch (Exception e) {
            throw new SchemaException(e, SchemaMessage.RESOLUTION_FAILED_REASON, uri, e.getMessage());
        }
    }

    public SchemaNode resolve(String ref, SchemaNode relativeTo) throws SchemaException {
        // Start with an empty root scope for a fresh resolution
        DynamicScope scope = new DynamicScope(null);
        currentScope.set(scope);
        try {
            return resolve(ref, relativeTo, scope);
        } finally {
            currentScope.remove(); // Prevent memory leaks
        }
    }

    public Schema getSchemaForClass(Class<?> clazz) {
        return getSchemaForClass(clazz, null, true);
    }

    public Schema getSchemaForClass(Class<?> clazz, List<TypeAnalyzer> typeAnalyzers) {
        return getSchemaForClass(clazz, typeAnalyzers, false);
    }

    public Schema getSchemaForClass(Class<?> clazz, List<TypeAnalyzer> typeAnalyzers, boolean retrieveExternalSchema) {
        URI uri = getSchemaUriOfClass(clazz);

        // Handle external schemas from the web
        if (retrieveExternalSchema && uri != null && UriScheme.of(uri) != UriScheme.CASCARA) {
            return getSchema(uri);
        }

        Schema schema = schemaDocCache.get(uri);
        if (schema == null) {
            // This calls the compiler which adds the compiled schema to the cache
            return generateSchemaForClass(clazz, typeAnalyzers);
        }
        return schema;
    }

    //
    // Cache
    //

    public void registerSchema(URI uri, Schema compiled) {
        schemaDocCache.put(uri, compiled);
        if (UriScheme.of(uri) == UriScheme.CASCARA) {
            CascaraSchemaUri schemaUri = CascaraSchemaUri.of(uri);
            if (schemaUri.getLifecycle() != Lifecycle.DYNAMIC) {
                SchemaStore.instance().put(schemaUri, compiled);
            }
        }
    }

    public void registerSchemaNode(URI uri, SchemaNode node) {
        schemaNodeCache.put(uri, node);
    }

    public Map<URI, Schema> getCachedSchemas() {
        return schemaDocCache;
    }

    //
    // DynamicScope
    // TODO:
    // This feels problematic if it were to be used from two places at the same time.
    //

    public SchemaNode resolve(String ref, SchemaNode relativeTo, DynamicScope scope) throws SchemaException {
        // This is public because it's used by LazySchemaNode
        // Set the ThreadLocal so the Compiler can find it during this resolution
        DynamicScope previous = currentScope.get();
        currentScope.set(scope);

        try {
            return resolveInternal(ref, relativeTo, scope);
        } catch (Exception e) {
            // TODO: if we reach here for core metaschema, it is a bug
            throw new SchemaException(e, SchemaMessage.RESOLUTION_FAILED_RELATIVE, ref, relativeTo);
        } finally {
            // Restore previous scope (handles nested resolutions)
            if (previous != null) {
                currentScope.set(previous);
            } else {
                currentScope.remove();
            }
        }
    }

    public DynamicScope getCurrentScope() {
        // This is public because it's used by SchemaCompiler
        return currentScope.get();
    }

    //
    // Private Methods
    //

    @Nullable
    private Class<?> getDefiningClass(URI uri) {
        if (uri == null) {
            throw new UnexpectedNullValueException("uri");
        }
        String uriString = uri.toString();
        Set<String> defs = Classes.Annotated.with(SchemaDefinition.class);
        for (String name : defs) {
            try {
                Class<?> candidate = Class.forName(name);
                String declaredSchemaUri = getDeclaredSchemaUri(candidate);
                if (uriString.equals(declaredSchemaUri)) {
                    return candidate;
                }
            } catch (NoClassDefFoundError | ClassNotFoundException | SecurityException | IllegalArgumentException e) {
            }
        }
        return null;
    }

    @NonNull
    private URI getSchemaUriOfClass(Class<?> clazz) {
        String declaredSchemaUri = getDeclaredSchemaUri(clazz);
        URI uri = declaredSchemaUri == null
            ? CascaraSchemaUri.of(clazz).toUri()
            : URI.create(declaredSchemaUri);
        return uri;
    }

    @Nullable
    private String getDeclaredSchemaUri(Class<?> clazz) {
        try {
            // TODO: Tidy this up
            for (Field field : clazz.getFields()) {
                SchemaID schemaId = field.getAnnotation(SchemaID.class);
                if (schemaId != null) {
                    field.setAccessible(true);
                    if (field.get(null) instanceof String s) {
                        return s;
                    }
                }
            }
        } catch (NoClassDefFoundError | SecurityException | IllegalArgumentException | IllegalAccessException e) {
        }
        return null;
    }

    private Schema generateSchemaForClass(Class<?> clazz, List<TypeAnalyzer> typeAnalyzers) throws SchemaException {
        // 1. Schemas for classes referenced by the specified class
        SchemaGenerator generator = new SchemaGenerator();
        if (typeAnalyzers != null) {
            for (TypeAnalyzer ta : typeAnalyzers) {
                generator.registerTypeAnalyzer(ta);
            }
        }
        Set<Class<?>> referencedClasses = generator.getReferencedClasses(clazz);
        generateSchemasForClasses(referencedClasses, generator);

        // 2. Schema for the specified class
        URI originUri = getSchemaUriOfClass(clazz);

        return compileSchemaForClass(clazz, originUri, generator);
    }

    private void generateSchemasForClasses(Set<Class<?>> referencedClasses, SchemaGenerator generator) throws SchemaException {
        for (Class<?> clazz : referencedClasses) {
            // TODO: Might want to use getSchemaUriOfClass here to handle static schema URIs
            URI originUri = CascaraSchemaUri.of(clazz).toUri();
            if (!schemaDocCache.containsKey(originUri)) {

                // SchemaCompiler compiler = new SchemaCompiler(this);
                // AstNode schemaDoc = generator.generate(clazz);
                // compiler.compile(schemaDoc, originUri);

                compileSchemaForClass(clazz, originUri, generator);

            }
        }
    }

    private Schema compileSchemaForClass(Class<?> clazz, URI id, SchemaGenerator generator) {
        SchemaCompiler compiler = new SchemaCompiler(this);
        AstNode schemaDoc = generator.generate(clazz);
        return compiler.compile(schemaDoc, id);
    }

    /// Internal version that carries the scope
    private SchemaNode resolveInternal(String ref, SchemaNode relativeTo, DynamicScope scope) throws SchemaException {
        URI baseUri = relativeTo.getOriginUri();
        URI targetUri;

        // 1. Intercept for $dynamicRef BEFORE standard URI resolution
        if (isDynamic(ref)) {
            String anchorName = extractAnchorName(ref);
            URI dynamicTarget = scope.findAnchor(anchorName);
            if (dynamicTarget != null) {
                targetUri = dynamicTarget;
            } else {
                // Fallback to standard fragment resolution if no anchor found
                targetUri = baseUri.resolve(ref);
            }
        } else {
            targetUri = baseUri.resolve(ref);
        }

        // If the compiled `SchemaNode` is cached, return it
        SchemaNode cachedNode = schemaNodeCache.get(targetUri);
        if (cachedNode != null) return cachedNode;

        Schema cachedDoc = schemaDocCache.get(targetUri);
        if (cachedDoc != null) return cachedDoc.getRoot();

        // 3. The Compiler/Document Load
        URI docUri = stripFragment(targetUri);
        Schema schemaDoc = getSchema(docUri); // This triggers compilation if needed

        // 4. Fragment Resolution
        String fragment = targetUri.getFragment();
        SchemaNode schemaNode = resolveFragment(schemaDoc, fragment);

        if (schemaNode == null) {
            throw new SchemaException(baseUri, ref, relativeTo.getStartLine(),
                                      relativeTo.getStartColumn(), SchemaMessage.RESOLUTION_FAILED);
        }

        // 5. Update Cache and return
        schemaNodeCache.put(targetUri, schemaNode);
        return schemaNode;
    }

    private SchemaNode resolveFragment(Schema schemaDoc, String fragment) {
        return resolveFragment(schemaDoc, fragment, new DynamicScope(null));
    }

    private SchemaNode updateScope(SchemaNode node, DynamicScope scope) {
        if (node == null) return null;

        // Check for $dynamicAnchor (using the extension map we set in the compiler)
        Object dynamicAnchor = node.getExtension(SchemaKeyword.DYNAMIC_ANCHOR.asString());
        if (dynamicAnchor instanceof String anchorName) {
            // Register this node's URI for this anchor name in the current resolution path
            scope.addAnchor(anchorName, node.getOriginUri());
        }
        return node;
    }

    private boolean isDynamic(String ref) {
        return ref != null && ref.startsWith("#") && !ref.contains("/");
    }

    private String extractAnchorName(String ref) {
        return ref.substring(1);
    }

    private SchemaNode resolveFragment(Schema schemaDoc, String fragment, DynamicScope scope) throws SchemaException {
        if (fragment == null || fragment.isEmpty() || fragment.equals("/")) {
            return updateScope(schemaDoc.getRoot(), scope);
        }

        AstNode targetAst = null;

        // 1. Resolve the AST location (Pointer or Anchor)
        if (fragment.startsWith("/")) {
            try {
                // Your existing SchemaUtils or Pointer logic
                targetAst = SchemaUtils.resolveFragment(schemaDoc.getRoot().getOriginAst(), fragment);
            } catch (Exception ignored) {}
        }

        if (targetAst == null) {
            // Your existing anchor lookup
            targetAst = findNodeByAnchor(schemaDoc.getRoot().getOriginAst(), fragment);
        }

        // 2. Map AST back to SchemaNode
        SchemaNode found = findNodeByAst(schemaDoc.getRoot(), targetAst);

        if (found == null) {
            throw new SchemaException(schemaDoc.getOriginUri(), fragment, SchemaMessage.NODE_NOT_FOUND, fragment);
        }

        // 3. Update the Dynamic Scope and return
        return updateScope(found, scope);
    }

    private SchemaNode findNodeByAst(SchemaNode root, AstNode targetAst) {
        // We use a set that uses reference equality (==) instead of .equals()
        return findNodeByAst(root, targetAst, 0, Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    private SchemaNode findNodeByAst(SchemaNode root, AstNode targetAst, int depth, Set<SchemaNode> visited) {
        if (root == null || targetAst == null) return null;

        // 1. Check if we've seen THIS specific instance before
        if (visited.contains(root)) {
            return null;
        }
        visited.add(root);

        // 2. Identity Check
        boolean matchesCurrent = root.getOriginAst() == targetAst;
        boolean matchesOriginal = (root instanceof LazySchemaNode lazy) &&
                                lazy.getInitialAst() == targetAst;

        if (matchesCurrent || matchesOriginal) {
            return root;
        }

        // 3. Traversal (Peeking)
        if (root instanceof LazySchemaNode lazy) {
            SchemaNode internal = lazy.peekResolved();
            // If it's already resolved, search inside the resolution
            if (internal != null && internal != root) {
                return findNodeByAst(internal, targetAst, depth + 1, visited);
            }
            return null;
        }

        // 4. Concrete Traversal
        if (root instanceof ObjectSchemaNode obj) {
            // Definitions usually contain the circular targets
            for (SchemaNode def : obj.getDefinitions().values()) {
                SchemaNode found = findNodeByAst(def, targetAst, depth + 1, visited);
                if (found != null) return found;
            }
            for (SchemaNode prop : obj.getProperties().values()) {
                SchemaNode found = findNodeByAst(prop, targetAst, depth + 1, visited);
                if (found != null) return found;
            }
        }

        if (root instanceof ArraySchemaNode arr) {
            // This is where workItem -> sprint -> workItem loop triggers
            return findNodeByAst(arr.getItemSchema(), targetAst, depth + 1, visited);
        }

        return null;
    }

    private AstNode findNodeByAnchor(AstNode root, String anchor) {
        if (root instanceof MapAstNode map) {
            // 1. Check if this specific node is the target
            String id = map.getString(SchemaKeyword.ID.asString());
            String nodeAnchor = map.getString(SchemaKeyword.ANCHOR.asString());

            String dynAnchor = map.getString(SchemaKeyword.DYNAMIC_ANCHOR.asString());

            if (anchor.equals(id) || anchor.equals(nodeAnchor) || anchor.equals(dynAnchor)) {
                return map;
            }

            if (anchor.equals(id) || anchor.equals(nodeAnchor)) {
                return map;
            }

            // 2. Recurse into children
            for (Object child : map.getEntries()) {
                if (child instanceof MapAstNode || child instanceof SequenceAstNode) {
                    AstNode found = findNodeByAnchor((AstNode)child, anchor);
                    if (found != null) return found;
                }
            }
        } else if (root instanceof SequenceAstNode seq) {
            // Recurse into array elements
            for (Object item : seq.getElements()) {
                AstNode found = findNodeByAnchor((AstNode)item, anchor);
                if (found != null) return found;
            }
        }
        return null;
    }

    private URI stripFragment(URI uri) {
        try {
            return new URI(uri.getScheme(), uri.getAuthority(), uri.getPath(), uri.getQuery(), null);
        } catch (Exception e) {
            return uri;
        }
    }

    private AstNode parseContent(ResourceContent res) {
        String contentType;
        if (res.contentType() == null) {
            contentType = "application/schema+json";
        } else {
            contentType = res.contentType().toString();
        }
        try {
            AstParser<?,?,?> parser;
            if (contentType.contains("json")) {
                parser = new JsonAstParser();
            } else {
                parser = new ProcessorFactory().createAstParser(contentType);
                if (parser == null) {
                    throw new IllegalStateException("Failed to find parser for " + contentType);
                }
            }
            return parser.parse(res.content());
        } catch (ServiceException e) {
            throw new IllegalStateException("Failed to load parser for " + contentType + ": " + e.getMessage(), e);
        }
    }

    /// Loads the core JSON Schema meta-schemas from the module's resources
    /// and registers them in the `schemaDocCache` using their official URIs.
    private void loadBuiltInMetaSchemas() {
        // 1. Load and cache the meta-schema content
        Properties props = new Properties();
        String propsPath = "/meta-schema/origin.properties";
        try (InputStream is = getClass().getResourceAsStream(propsPath)) {
            if (is == null) return;

            props.load(is);

            for (String fileName : props.stringPropertyNames()) {
                String publicUriStr = props.getProperty(fileName);
                URI publicUri = URI.create(publicUriStr);

                try (InputStream schemaStream = getClass().getResourceAsStream("/meta-schema/" + fileName)) {
                    if (schemaStream != null) {
                        byte[] bytes = schemaStream.readAllBytes();
                        String jsonContent = new String(bytes, StandardCharsets.UTF_8);
                        ResourceContent resource = new ResourceContent(jsonContent, null);
                        metaSchemaResources.put(publicUri, resource);
                    }
                }
            }
        } catch (IOException e) {
            throw new SchemaException((URI)null, e, SchemaMessage.META_INITIALIZATION_FAILURE);
        }

        // 2. Temporarily swap the content loader for one that only loads cached meta schemas
        ContentLoader realLoader = contentLoaderService;
        contentLoaderService = new ContentLoader() {
            @Override
            public ResourceContent getContent(URI uri) throws LocalizableIOException {
                return metaSchemaResources.get(uri);
            }
        };

        // 3. Compile and cache the meta schemas
        for (URI metaSchemaUri : metaSchemaResources.keySet()) {
            getSchema(metaSchemaUri);
        }

        // 4. Restore the real content loader
        contentLoaderService = realLoader;
    }

    private class SchemaContentLoader implements ContentLoader {
        @Override
        public ResourceContent getContent(URI uri) throws IOException {
            return IOUtils.getResource(uri);
        }
    }
}