// src/worker.ts
import { DurableObject } from "cloudflare:workers";

// node_modules/hono/dist/compose.js
var compose = (middleware, onError, onNotFound) => {
  return (context, next) => {
    let index = -1;
    return dispatch(0);
    async function dispatch(i) {
      if (i <= index) {
        throw new Error("next() called multiple times");
      }
      index = i;
      let res;
      let isError = false;
      let handler;
      if (middleware[i]) {
        handler = middleware[i][0][0];
        context.req.routeIndex = i;
      } else {
        handler = i === middleware.length && next || void 0;
      }
      if (handler) {
        try {
          res = await handler(context, () => dispatch(i + 1));
        } catch (err) {
          if (err instanceof Error && onError) {
            context.error = err;
            res = await onError(err, context);
            isError = true;
          } else {
            throw err;
          }
        }
      } else {
        if (context.finalized === false && onNotFound) {
          res = await onNotFound(context);
        }
      }
      if (res && (context.finalized === false || isError)) {
        context.res = res;
      }
      return context;
    }
  };
};

// node_modules/hono/dist/http-exception.js
var HTTPException = class extends Error {
  res;
  status;
  /**
   * Creates an instance of `HTTPException`.
   * @param status - HTTP status code for the exception. Defaults to 500.
   * @param options - Additional options for the exception.
   */
  constructor(status = 500, options) {
    super(options?.message, { cause: options?.cause });
    this.res = options?.res;
    this.status = status;
  }
  /**
   * Returns the response object associated with the exception.
   * If a response object is not provided, a new response is created with the error message and status code.
   * @returns The response object.
   */
  getResponse() {
    if (this.res) {
      const newResponse = new Response(this.res.body, {
        status: this.status,
        headers: this.res.headers
      });
      return newResponse;
    }
    return new Response(this.message, {
      status: this.status
    });
  }
};

// node_modules/hono/dist/request/constants.js
var GET_MATCH_RESULT = /* @__PURE__ */ Symbol();

// node_modules/hono/dist/utils/buffer.js
var bufferToFormData = (arrayBuffer, contentType) => {
  const response = new Response(arrayBuffer, {
    headers: {
      // Normalize the media type (case-insensitive) while keeping parameters like the boundary
      "Content-Type": contentType.replace(/^[^;]+/, (mediaType) => mediaType.toLowerCase())
    }
  });
  return response.formData();
};

// node_modules/hono/dist/utils/body.js
var MAX_NESTING_DEPTH = 32;
var MAX_NESTED_OBJECTS = 1e4;
var isRawRequest = (request) => "headers" in request;
var parseBody = async (request, options = /* @__PURE__ */ Object.create(null)) => {
  const { all = false, dot = false } = options;
  const headers = isRawRequest(request) ? request.headers : request.raw.headers;
  const contentType = headers.get("Content-Type");
  const mediaType = contentType?.split(";")[0].trim().toLowerCase();
  if (mediaType === "multipart/form-data" || mediaType === "application/x-www-form-urlencoded") {
    return parseFormData(request, { all, dot });
  }
  return {};
};
async function parseFormData(request, options) {
  if (!isRawRequest(request) && request.bodyCache.formData) {
    return convertFormDataToBodyData(
      await request.bodyCache.formData,
      options
    );
  }
  const headers = isRawRequest(request) ? request.headers : request.raw.headers;
  const arrayBuffer = await request.arrayBuffer();
  const formDataPromise = bufferToFormData(arrayBuffer, headers.get("Content-Type") || "");
  if (!isRawRequest(request)) {
    request.bodyCache.formData = formDataPromise;
  }
  const formData = await formDataPromise;
  if (formData) {
    return convertFormDataToBodyData(formData, options);
  }
  return {};
}
function convertFormDataToBodyData(formData, options) {
  const form = /* @__PURE__ */ Object.create(null);
  const nestingState = { count: 0 };
  formData.forEach((value, key) => {
    const shouldParseAllValues = options.all || key.endsWith("[]");
    if (!shouldParseAllValues) {
      form[key] = value;
    } else {
      handleParsingAllValues(form, key, value);
    }
  });
  if (options.dot) {
    Object.entries(form).forEach(([key, value]) => {
      const shouldParseDotValues = key.includes(".");
      if (shouldParseDotValues) {
        handleParsingNestedValues(form, key, value, nestingState);
        delete form[key];
      }
    });
  }
  return form;
}
var handleParsingAllValues = (form, key, value) => {
  if (form[key] !== void 0) {
    if (Array.isArray(form[key])) {
      ;
      form[key].push(value);
    } else {
      form[key] = [form[key], value];
    }
  } else {
    if (!key.endsWith("[]")) {
      form[key] = value;
    } else {
      form[key] = [value];
    }
  }
};
var handleParsingNestedValues = (form, key, value, state) => {
  if (/(?:^|\.)__proto__\./.test(key)) {
    return;
  }
  let nestedForm = form;
  const keys = key.split(".", MAX_NESTING_DEPTH + 2);
  if (keys.length > MAX_NESTING_DEPTH + 1) {
    throwNestingLimitExceeded();
  }
  keys.forEach((key2, index) => {
    if (index === keys.length - 1) {
      nestedForm[key2] = value;
    } else {
      if (!nestedForm[key2] || typeof nestedForm[key2] !== "object" || Array.isArray(nestedForm[key2]) || nestedForm[key2] instanceof File) {
        if (state.count++ >= MAX_NESTED_OBJECTS) {
          throwNestingLimitExceeded();
        }
        nestedForm[key2] = /* @__PURE__ */ Object.create(null);
      }
      nestedForm = nestedForm[key2];
    }
  });
};
var throwNestingLimitExceeded = () => {
  throw new Error("Nesting limit exceeded");
};

// node_modules/hono/dist/utils/url.js
var splitPath = (path) => {
  const paths = path.split("/");
  if (paths[0] === "") {
    paths.shift();
  }
  return paths;
};
var splitRoutingPath = (routePath) => {
  const { groups, path } = extractGroupsFromPath(routePath);
  const paths = splitPath(path);
  return replaceGroupMarks(paths, groups);
};
var extractGroupsFromPath = (path) => {
  const groups = [];
  path = path.replace(/\{[^}]+\}/g, (match2, index) => {
    const mark = `@${index}`;
    groups.push([mark, match2]);
    return mark;
  });
  return { groups, path };
};
var replaceGroupMarks = (paths, groups) => {
  for (let i = groups.length - 1; i >= 0; i--) {
    const [mark] = groups[i];
    for (let j = paths.length - 1; j >= 0; j--) {
      if (paths[j].includes(mark)) {
        paths[j] = paths[j].replace(mark, groups[i][1]);
        break;
      }
    }
  }
  return paths;
};
var patternCache = {};
var getPattern = (label, next) => {
  if (label === "*") {
    return "*";
  }
  const match2 = label.match(/^\:([^\{\}]+)(?:\{(.+)\})?$/);
  if (match2) {
    const cacheKey = `${label}#${next}`;
    if (!patternCache[cacheKey]) {
      if (match2[2]) {
        patternCache[cacheKey] = next && next[0] !== ":" && next[0] !== "*" ? [cacheKey, match2[1], new RegExp(`^${match2[2]}(?=/${next})`)] : [label, match2[1], new RegExp(`^${match2[2]}$`)];
      } else {
        patternCache[cacheKey] = [label, match2[1], true];
      }
    }
    return patternCache[cacheKey];
  }
  return null;
};
var tryDecode = (str, decoder) => {
  try {
    return decoder(str);
  } catch {
    return str.replace(/(?:%[0-9A-Fa-f]{2})+/g, (match2) => {
      try {
        return decoder(match2);
      } catch {
        return match2;
      }
    });
  }
};
var tryDecodeURI = (str) => tryDecode(str, decodeURI);
var getPath = (request) => {
  const url = request.url;
  const start = url.indexOf("/", url.indexOf(":") + 4);
  let i = start;
  for (; i < url.length; i++) {
    const charCode = url.charCodeAt(i);
    if (charCode === 37) {
      const queryIndex = url.indexOf("?", i);
      const hashIndex = url.indexOf("#", i);
      const end = queryIndex === -1 ? hashIndex === -1 ? void 0 : hashIndex : hashIndex === -1 ? queryIndex : Math.min(queryIndex, hashIndex);
      const path = url.slice(start, end);
      return tryDecodeURI(path.includes("%25") ? path.replace(/%25/g, "%2525") : path);
    } else if (charCode === 63 || charCode === 35) {
      break;
    }
  }
  return url.slice(start, i);
};
var getPathNoStrict = (request) => {
  const result = getPath(request);
  return result.length > 1 && result.at(-1) === "/" ? result.slice(0, -1) : result;
};
var mergePath = (base, sub, ...rest) => {
  if (rest.length) {
    sub = mergePath(sub, ...rest);
  }
  return `${base?.[0] === "/" ? "" : "/"}${base}${sub === "/" ? "" : `${base?.at(-1) === "/" ? "" : "/"}${sub?.[0] === "/" ? sub.slice(1) : sub}`}`;
};
var checkOptionalParameter = (path) => {
  if (path.charCodeAt(path.length - 1) !== 63 || !path.includes(":")) {
    return null;
  }
  const segments = path.split("/");
  const results = [];
  let basePath = "";
  segments.forEach((segment) => {
    if (segment !== "" && !/\:/.test(segment)) {
      basePath += "/" + segment;
    } else if (/\:/.test(segment)) {
      if (segment.charCodeAt(segment.length - 1) === 63) {
        if (results.length === 0 && basePath === "") {
          results.push("/");
        } else {
          results.push(basePath);
        }
        const optionalSegment = segment.slice(0, -1);
        basePath += "/" + optionalSegment;
        results.push(basePath);
      } else {
        basePath += "/" + segment;
      }
    }
  });
  return results.filter((v, i, a) => a.indexOf(v) === i);
};
var tryDecodeURIComponent = (str) => str.indexOf("%") !== -1 ? tryDecode(str, decodeURIComponent_) : str;
var _decodeURI = (value) => {
  if (value.indexOf("+") !== -1) {
    value = value.replace(/\+/g, " ");
  }
  return tryDecodeURIComponent(value);
};
var _getQueryParam = (url, key, multiple) => {
  const hashIndex = url.indexOf("#", 8);
  if (hashIndex !== -1) {
    url = url.slice(0, hashIndex);
  }
  let encoded;
  if (!multiple && key && key.indexOf("%") === -1 && key.indexOf("+") === -1) {
    let keyIndex2 = url.indexOf("?", 8);
    if (keyIndex2 === -1) {
      return void 0;
    }
    if (!url.startsWith(key, keyIndex2 + 1)) {
      keyIndex2 = url.indexOf(`&${key}`, keyIndex2 + 1);
    }
    while (keyIndex2 !== -1) {
      const trailingKeyCode = url.charCodeAt(keyIndex2 + key.length + 1);
      if (trailingKeyCode === 61) {
        const valueIndex = keyIndex2 + key.length + 2;
        const endIndex = url.indexOf("&", valueIndex);
        return _decodeURI(url.slice(valueIndex, endIndex === -1 ? void 0 : endIndex));
      } else if (trailingKeyCode == 38 || isNaN(trailingKeyCode)) {
        return "";
      }
      keyIndex2 = url.indexOf(`&${key}`, keyIndex2 + 1);
    }
    encoded = /[%+]/.test(url);
    if (!encoded) {
      return void 0;
    }
  }
  const results = /* @__PURE__ */ Object.create(null);
  encoded ??= /[%+]/.test(url);
  let keyIndex = url.indexOf("?", 8);
  while (keyIndex !== -1) {
    const nextKeyIndex = url.indexOf("&", keyIndex + 1);
    let valueIndex = url.indexOf("=", keyIndex);
    if (valueIndex > nextKeyIndex && nextKeyIndex !== -1) {
      valueIndex = -1;
    }
    let name = url.slice(
      keyIndex + 1,
      valueIndex === -1 ? nextKeyIndex === -1 ? void 0 : nextKeyIndex : valueIndex
    );
    if (encoded) {
      name = _decodeURI(name);
    }
    keyIndex = nextKeyIndex;
    if (name === "") {
      continue;
    }
    let value;
    if (valueIndex === -1) {
      value = "";
    } else {
      value = url.slice(valueIndex + 1, nextKeyIndex === -1 ? void 0 : nextKeyIndex);
      if (encoded) {
        value = _decodeURI(value);
      }
    }
    if (multiple) {
      if (!(results[name] && Array.isArray(results[name]))) {
        results[name] = [];
      }
      ;
      results[name].push(value);
    } else {
      results[name] ??= value;
    }
  }
  return key ? results[key] : results;
};
var getQueryParam = _getQueryParam;
var getQueryParams = (url, key) => {
  return _getQueryParam(url, key, true);
};
var decodeURIComponent_ = decodeURIComponent;

// node_modules/hono/dist/request.js
var HonoRequest = class {
  /**
   * `.raw` can get the raw Request object.
   *
   * @see {@link https://hono.dev/docs/api/request#raw}
   *
   * @example
   * ```ts
   * // For Cloudflare Workers
   * app.post('/', async (c) => {
   *   const metadata = c.req.raw.cf?.hostMetadata?
   *   ...
   * })
   * ```
   */
  raw;
  #validatedData;
  // Short name of validatedData
  #matchResult;
  routeIndex = 0;
  /**
   * `.path` can get the pathname of the request.
   *
   * @see {@link https://hono.dev/docs/api/request#path}
   *
   * @example
   * ```ts
   * app.get('/about/me', (c) => {
   *   const pathname = c.req.path // `/about/me`
   * })
   * ```
   */
  path;
  bodyCache = {};
  constructor(request, path = "/", matchResult = [[]]) {
    this.raw = request;
    this.path = path;
    this.#matchResult = matchResult;
  }
  param(key) {
    return key ? this.#getDecodedParam(key) : this.#getAllDecodedParams();
  }
  #getDecodedParam(key) {
    const paramKey = this.#matchResult[0][this.routeIndex]?.[1][key];
    const param = this.#getParamValue(paramKey);
    return param && tryDecodeURIComponent(param);
  }
  #getAllDecodedParams() {
    const decoded = {};
    const keys = Object.keys(this.#matchResult[0][this.routeIndex]?.[1] ?? {});
    for (const key of keys) {
      const value = this.#getParamValue(this.#matchResult[0][this.routeIndex][1][key]);
      if (value !== void 0) {
        decoded[key] = tryDecodeURIComponent(value);
      }
    }
    return decoded;
  }
  #getParamValue(paramKey) {
    return this.#matchResult[1] ? this.#matchResult[1][paramKey] : paramKey;
  }
  query(key) {
    return getQueryParam(this.url, key);
  }
  queries(key) {
    return getQueryParams(this.url, key);
  }
  header(name) {
    if (name) {
      return this.raw.headers.get(name) ?? void 0;
    }
    const headerData = /* @__PURE__ */ Object.create(null);
    this.raw.headers.forEach((value, key) => {
      headerData[key] = value;
    });
    return headerData;
  }
  async parseBody(options) {
    return parseBody(this, options);
  }
  #cachedBody = (key) => {
    const { bodyCache, raw: raw2 } = this;
    const cachedBody = bodyCache[key];
    if (cachedBody) {
      return cachedBody;
    }
    for (const anyCachedKey in bodyCache) {
      return bodyCache[anyCachedKey].then((body) => {
        if (anyCachedKey === "json") {
          body = JSON.stringify(body);
        }
        const contentType = anyCachedKey === "formData" ? void 0 : raw2.headers.get("content-type");
        return new Response(body, {
          headers: contentType ? { "Content-Type": contentType } : void 0
        })[key]();
      });
    }
    return bodyCache[key] = raw2[key]();
  };
  /**
   * `.json()` can parse Request body of type `application/json`
   *
   * @see {@link https://hono.dev/docs/api/request#json}
   *
   * @example
   * ```ts
   * app.post('/entry', async (c) => {
   *   const body = await c.req.json()
   * })
   * ```
   */
  json() {
    return this.#cachedBody("text").then((text) => JSON.parse(text));
  }
  /**
   * `.text()` can parse Request body of type `text/plain`
   *
   * @see {@link https://hono.dev/docs/api/request#text}
   *
   * @example
   * ```ts
   * app.post('/entry', async (c) => {
   *   const body = await c.req.text()
   * })
   * ```
   */
  text() {
    return this.#cachedBody("text");
  }
  /**
   * `.arrayBuffer()` parse Request body as an `ArrayBuffer`
   *
   * @see {@link https://hono.dev/docs/api/request#arraybuffer}
   *
   * @example
   * ```ts
   * app.post('/entry', async (c) => {
   *   const body = await c.req.arrayBuffer()
   * })
   * ```
   */
  arrayBuffer() {
    return this.#cachedBody("arrayBuffer");
  }
  /**
   * `.bytes()` parses the request body as a `Uint8Array`.
   *
   * @see {@link https://hono.dev/docs/api/request#bytes}
   *
   * @example
   * ```ts
   * app.post('/entry', async (c) => {
   *   const body = await c.req.bytes()
   * })
   * ```
   */
  bytes() {
    return this.#cachedBody("arrayBuffer").then((buffer) => new Uint8Array(buffer));
  }
  /**
   * Parses the request body as a `Blob`.
   * @example
   * ```ts
   * app.post('/entry', async (c) => {
   *   const body = await c.req.blob();
   * });
   * ```
   * @see https://hono.dev/docs/api/request#blob
   */
  blob() {
    return this.#cachedBody("blob");
  }
  /**
   * Parses the request body as `FormData`.
   * @example
   * ```ts
   * app.post('/entry', async (c) => {
   *   const body = await c.req.formData();
   * });
   * ```
   * @see https://hono.dev/docs/api/request#formdata
   */
  formData() {
    return this.#cachedBody("formData");
  }
  /**
   * Adds validated data to the request.
   *
   * @param target - The target of the validation.
   * @param data - The validated data to add.
   */
  addValidatedData(target, data) {
    ;
    (this.#validatedData ??= {})[target] = data;
  }
  valid(target) {
    return this.#validatedData?.[target];
  }
  /**
   * `.url()` can get the request url strings.
   *
   * @see {@link https://hono.dev/docs/api/request#url}
   *
   * @example
   * ```ts
   * app.get('/about/me', (c) => {
   *   const url = c.req.url // `http://localhost:8787/about/me`
   *   ...
   * })
   * ```
   */
  get url() {
    return this.raw.url;
  }
  /**
   * `.method()` can get the method name of the request.
   *
   * @see {@link https://hono.dev/docs/api/request#method}
   *
   * @example
   * ```ts
   * app.get('/about/me', (c) => {
   *   const method = c.req.method // `GET`
   * })
   * ```
   */
  get method() {
    return this.raw.method;
  }
  get [GET_MATCH_RESULT]() {
    return this.#matchResult;
  }
  /**
   * `.matchedRoutes()` can return a matched route in the handler
   *
   * @deprecated
   *
   * Use matchedRoutes helper defined in "hono/route" instead.
   *
   * @see {@link https://hono.dev/docs/api/request#matchedroutes}
   *
   * @example
   * ```ts
   * app.use('*', async function logger(c, next) {
   *   await next()
   *   c.req.matchedRoutes.forEach(({ handler, method, path }, i) => {
   *     const name = handler.name || (handler.length < 2 ? '[handler]' : '[middleware]')
   *     console.log(
   *       method,
   *       ' ',
   *       path,
   *       ' '.repeat(Math.max(10 - path.length, 0)),
   *       name,
   *       i === c.req.routeIndex ? '<- respond from here' : ''
   *     )
   *   })
   * })
   * ```
   */
  get matchedRoutes() {
    return this.#matchResult[0].map(([[, route]]) => route);
  }
  /**
   * `routePath()` can retrieve the path registered within the handler
   *
   * @deprecated
   *
   * Use routePath helper defined in "hono/route" instead.
   *
   * @see {@link https://hono.dev/docs/api/request#routepath}
   *
   * @example
   * ```ts
   * app.get('/posts/:id', (c) => {
   *   return c.json({ path: c.req.routePath })
   * })
   * ```
   */
  get routePath() {
    return this.#matchResult[0].map(([[, route]]) => route)[this.routeIndex].path;
  }
};

// node_modules/hono/dist/utils/html.js
var HtmlEscapedCallbackPhase = {
  Stringify: 1,
  BeforeStream: 2,
  Stream: 3
};
var raw = (value, callbacks) => {
  const escapedString = new String(value);
  escapedString.isEscaped = true;
  escapedString.callbacks = callbacks;
  return escapedString;
};
var resolveCallback = async (str, phase, preserveCallbacks, context, buffer) => {
  if (typeof str === "object" && !(str instanceof String)) {
    if (!(str instanceof Promise)) {
      str = str.toString();
    }
    if (str instanceof Promise) {
      str = await str;
    }
  }
  const callbacks = str.callbacks;
  if (!callbacks?.length) {
    return Promise.resolve(str);
  }
  if (buffer) {
    buffer[0] += str;
  } else {
    buffer = [str];
  }
  const resStr = Promise.all(callbacks.map((c) => c({ phase, buffer, context }))).then(
    (res) => Promise.all(
      res.filter(Boolean).map((str2) => resolveCallback(str2, phase, false, context, buffer))
    ).then(() => buffer[0])
  );
  if (preserveCallbacks) {
    return raw(await resStr, callbacks);
  } else {
    return resStr;
  }
};

// node_modules/hono/dist/context.js
var TEXT_PLAIN = "text/plain; charset=UTF-8";
var setDefaultContentType = (contentType, headers) => {
  return {
    "Content-Type": contentType,
    ...headers
  };
};
var createResponseInstance = (body, init) => new Response(body, init);
var Context = class {
  #rawRequest;
  #req;
  /**
   * `.env` can get bindings (environment variables, secrets, KV namespaces, D1 database, R2 bucket etc.) in Cloudflare Workers.
   *
   * @see {@link https://hono.dev/docs/api/context#env}
   *
   * @example
   * ```ts
   * // Environment object for Cloudflare Workers
   * app.get('*', async c => {
   *   const counter = c.env.COUNTER
   * })
   * ```
   */
  env = {};
  #var;
  finalized = false;
  /**
   * `.error` can get the error object from the middleware if the Handler throws an error.
   *
   * @see {@link https://hono.dev/docs/api/context#error}
   *
   * @example
   * ```ts
   * app.use('*', async (c, next) => {
   *   await next()
   *   if (c.error) {
   *     // do something...
   *   }
   * })
   * ```
   */
  error;
  #status;
  #executionCtx;
  #res;
  #layout;
  #renderer;
  #notFoundHandler;
  #preparedHeaders;
  #matchResult;
  #path;
  /**
   * Creates an instance of the Context class.
   *
   * @param req - The Request object.
   * @param options - Optional configuration options for the context.
   */
  constructor(req, options) {
    this.#rawRequest = req;
    if (options) {
      this.#executionCtx = options.executionCtx;
      this.env = options.env;
      this.#notFoundHandler = options.notFoundHandler;
      this.#path = options.path;
      this.#matchResult = options.matchResult;
    }
  }
  /**
   * `.req` is the instance of {@link HonoRequest}.
   */
  get req() {
    this.#req ??= new HonoRequest(this.#rawRequest, this.#path, this.#matchResult);
    return this.#req;
  }
  /**
   * @see {@link https://hono.dev/docs/api/context#event}
   * The FetchEvent associated with the current request.
   *
   * @throws Will throw an error if the context does not have a FetchEvent.
   */
  get event() {
    if (this.#executionCtx && "respondWith" in this.#executionCtx) {
      return this.#executionCtx;
    } else {
      throw Error("This context has no FetchEvent");
    }
  }
  /**
   * @see {@link https://hono.dev/docs/api/context#executionctx}
   * The ExecutionContext associated with the current request.
   *
   * @throws Will throw an error if the context does not have an ExecutionContext.
   */
  get executionCtx() {
    if (this.#executionCtx) {
      return this.#executionCtx;
    } else {
      throw Error("This context has no ExecutionContext");
    }
  }
  /**
   * @see {@link https://hono.dev/docs/api/context#res}
   * The Response object for the current request.
   */
  get res() {
    return this.#res ||= createResponseInstance(null, {
      headers: this.#preparedHeaders ??= new Headers()
    });
  }
  /**
   * Sets the Response object for the current request.
   *
   * @param _res - The Response object to set.
   */
  set res(_res) {
    if (this.#res && _res) {
      _res = createResponseInstance(_res.body, _res);
      for (const [k, v] of this.#res.headers.entries()) {
        if (k === "content-type") {
          continue;
        }
        if (k === "set-cookie") {
          const cookies = this.#res.headers.getSetCookie();
          _res.headers.delete("set-cookie");
          for (const cookie of cookies) {
            _res.headers.append("set-cookie", cookie);
          }
        } else {
          _res.headers.set(k, v);
        }
      }
    }
    this.#res = _res;
    this.finalized = true;
  }
  /**
   * `.render()` can create a response within a layout.
   *
   * @see {@link https://hono.dev/docs/api/context#render-setrenderer}
   *
   * @example
   * ```ts
   * app.get('/', (c) => {
   *   return c.render('Hello!')
   * })
   * ```
   */
  render = (...args) => {
    this.#renderer ??= (content) => this.html(content);
    return this.#renderer(...args);
  };
  /**
   * Sets the layout for the response.
   *
   * @param layout - The layout to set.
   * @returns The layout function.
   */
  setLayout = (layout) => this.#layout = layout;
  /**
   * Gets the current layout for the response.
   *
   * @returns The current layout function.
   */
  getLayout = () => this.#layout;
  /**
   * `.setRenderer()` can set the layout in the custom middleware.
   *
   * @see {@link https://hono.dev/docs/api/context#render-setrenderer}
   *
   * @example
   * ```tsx
   * app.use('*', async (c, next) => {
   *   c.setRenderer((content) => {
   *     return c.html(
   *       <html>
   *         <body>
   *           <p>{content}</p>
   *         </body>
   *       </html>
   *     )
   *   })
   *   await next()
   * })
   * ```
   */
  setRenderer = (renderer) => {
    this.#renderer = renderer;
  };
  /**
   * `.header()` can set headers.
   *
   * @see {@link https://hono.dev/docs/api/context#header}
   *
   * @example
   * ```ts
   * app.get('/welcome', (c) => {
   *   // Set headers
   *   c.header('X-Message', 'Hello!')
   *   c.header('Content-Type', 'text/plain')
   *
   *   // Append multiple headers using the append option (e.g. Vary)
   *   c.header('Vary', 'Accept-Encoding', { append: true })
   *   c.header('Vary', 'User-Agent', { append: true })
   *
   *   return c.body('Thank you for coming')
   * })
   * ```
   */
  header = (name, value, options) => {
    if (this.finalized) {
      this.#res = createResponseInstance(this.#res.body, this.#res);
    }
    const headers = this.#res ? this.#res.headers : this.#preparedHeaders ??= new Headers();
    if (value === void 0) {
      headers.delete(name);
    } else if (options?.append) {
      headers.append(name, value);
    } else {
      headers.set(name, value);
    }
  };
  status = (status) => {
    this.#status = status;
  };
  /**
   * `.set()` can set the value specified by the key.
   *
   * @see {@link https://hono.dev/docs/api/context#set-get}
   *
   * @example
   * ```ts
   * app.use('*', async (c, next) => {
   *   c.set('message', 'Hono is hot!!')
   *   await next()
   * })
   * ```
   */
  set = (key, value) => {
    this.#var ??= /* @__PURE__ */ new Map();
    this.#var.set(key, value);
  };
  /**
   * `.get()` can use the value specified by the key.
   *
   * @see {@link https://hono.dev/docs/api/context#set-get}
   *
   * @example
   * ```ts
   * app.get('/', (c) => {
   *   const message = c.get('message')
   *   return c.text(`The message is "${message}"`)
   * })
   * ```
   */
  get = (key) => {
    return this.#var ? this.#var.get(key) : void 0;
  };
  /**
   * `.var` can access the value of a variable.
   *
   * @see {@link https://hono.dev/docs/api/context#var}
   *
   * @example
   * ```ts
   * const result = c.var.client.oneMethod()
   * ```
   */
  // c.var.propName is a read-only
  get var() {
    if (!this.#var) {
      return {};
    }
    return Object.fromEntries(this.#var);
  }
  #newResponse(data, arg, headers) {
    let responseHeaders = this.#res ? new Headers(this.#res.headers) : this.#preparedHeaders;
    if (typeof arg === "object" && arg.headers) {
      responseHeaders ??= new Headers();
      for (const [key, value] of new Headers(arg.headers)) {
        if (key === "set-cookie") {
          responseHeaders.append(key, value);
        } else {
          responseHeaders.set(key, value);
        }
      }
    }
    if (headers) {
      if (!responseHeaders) {
        let count = 0;
        for (const k in headers) {
          if (++count > 1 || typeof headers[k] !== "string") {
            responseHeaders = new Headers();
            break;
          }
        }
      }
      if (responseHeaders) {
        for (const k in headers) {
          const v = headers[k];
          if (typeof v === "string") {
            responseHeaders.set(k, v);
          } else {
            responseHeaders.delete(k);
            for (const v2 of v) {
              responseHeaders.append(k, v2);
            }
          }
        }
      }
    }
    const status = typeof arg === "number" ? arg : arg?.status ?? this.#status;
    return createResponseInstance(data, {
      status,
      headers: responseHeaders ?? headers
    });
  }
  newResponse = (...args) => this.#newResponse(...args);
  /**
   * `.body()` can return the HTTP response.
   * You can set headers with `.header()` and set HTTP status code with `.status`.
   * This can also be set in `.text()`, `.json()` and so on.
   *
   * @see {@link https://hono.dev/docs/api/context#body}
   *
   * @example
   * ```ts
   * app.get('/welcome', (c) => {
   *   // Set headers
   *   c.header('X-Message', 'Hello!')
   *   c.header('Content-Type', 'text/plain')
   *   // Set HTTP status code
   *   c.status(201)
   *
   *   // Return the response body
   *   return c.body('Thank you for coming')
   * })
   * ```
   */
  body = (data, arg, headers) => this.#newResponse(data, arg, headers);
  /**
   * `.text()` can render text as `Content-Type:text/plain`.
   *
   * @see {@link https://hono.dev/docs/api/context#text}
   *
   * @example
   * ```ts
   * app.get('/say', (c) => {
   *   return c.text('Hello!')
   * })
   * ```
   */
  text = (text, arg, headers) => {
    return !this.#preparedHeaders && !this.#status && !arg && !headers && !this.finalized ? new Response(text) : this.#newResponse(
      text,
      arg,
      setDefaultContentType(TEXT_PLAIN, headers)
    );
  };
  /**
   * `.json()` can render JSON as `Content-Type:application/json`.
   *
   * @see {@link https://hono.dev/docs/api/context#json}
   *
   * @example
   * ```ts
   * app.get('/api', (c) => {
   *   return c.json({ message: 'Hello!' })
   * })
   * ```
   */
  json = (object, arg, headers) => {
    return this.#newResponse(
      JSON.stringify(object),
      arg,
      setDefaultContentType("application/json", headers)
    );
  };
  html = (html, arg, headers) => {
    const res = (html2) => this.#newResponse(html2, arg, setDefaultContentType("text/html; charset=UTF-8", headers));
    return typeof html === "object" ? resolveCallback(html, HtmlEscapedCallbackPhase.Stringify, false, {}).then(res) : res(html);
  };
  /**
   * `.redirect()` can Redirect, default status code is 302.
   *
   * @see {@link https://hono.dev/docs/api/context#redirect}
   *
   * @example
   * ```ts
   * app.get('/redirect', (c) => {
   *   return c.redirect('/')
   * })
   * app.get('/redirect-permanently', (c) => {
   *   return c.redirect('/', 301)
   * })
   * ```
   */
  redirect = (location, status) => {
    const locationString = String(location);
    this.header(
      "Location",
      // Multibytes should be encoded
      // eslint-disable-next-line no-control-regex
      !/[^\x00-\xFF]/.test(locationString) ? locationString : encodeURI(locationString)
    );
    return this.newResponse(null, status ?? 302);
  };
  /**
   * `.notFound()` can return the Not Found Response.
   *
   * @see {@link https://hono.dev/docs/api/context#notfound}
   *
   * @example
   * ```ts
   * app.get('/notfound', (c) => {
   *   return c.notFound()
   * })
   * ```
   */
  notFound = () => {
    this.#notFoundHandler ??= () => createResponseInstance();
    return this.#notFoundHandler(this);
  };
};

// node_modules/hono/dist/router.js
var METHOD_NAME_ALL = "ALL";
var METHOD_NAME_ALL_LOWERCASE = "all";
var METHODS = ["get", "post", "put", "delete", "options", "patch", "query"];
var MESSAGE_MATCHER_IS_ALREADY_BUILT = "Can not add a route since the matcher is already built.";
var UnsupportedPathError = class extends Error {
};

// node_modules/hono/dist/utils/constants.js
var COMPOSED_HANDLER = "__COMPOSED_HANDLER";

// node_modules/hono/dist/hono-base.js
var notFoundHandler = (c) => {
  return c.text("404 Not Found", 404);
};
var errorHandler = (err, c) => {
  if ("getResponse" in err) {
    const res = err.getResponse();
    return c.newResponse(res.body, res);
  }
  console.error(err);
  return c.text("Internal Server Error", 500);
};
var Hono = class _Hono {
  get;
  post;
  put;
  delete;
  options;
  patch;
  query;
  all;
  on;
  use;
  /*
    This class is like an abstract class and does not have a router.
    To use it, inherit the class and implement router in the constructor.
  */
  router;
  getPath;
  // Cannot use `#` because it requires visibility at JavaScript runtime.
  _basePath = "/";
  #path = "/";
  routes = [];
  constructor(options = {}) {
    const allMethods = [...METHODS, METHOD_NAME_ALL_LOWERCASE];
    allMethods.forEach((method) => {
      this[method] = (args1, ...args) => {
        const methodName = method.toUpperCase();
        if (typeof args1 === "string") {
          this.#path = args1;
        } else {
          this.#addRoute(methodName, this.#path, args1);
        }
        args.forEach((handler) => {
          this.#addRoute(methodName, this.#path, handler);
        });
        return this;
      };
    });
    this.on = (method, path, ...handlers) => {
      for (const p of [path].flat()) {
        this.#path = p;
        for (const m of [method].flat()) {
          const methodName = m.toUpperCase();
          for (const handler of handlers) {
            this.#addRoute(methodName, this.#path, handler);
          }
        }
      }
      return this;
    };
    this.use = (arg1, ...handlers) => {
      if (typeof arg1 === "string") {
        this.#path = arg1;
      } else {
        this.#path = "*";
        handlers.unshift(arg1);
      }
      handlers.forEach((handler) => {
        this.#addRoute(METHOD_NAME_ALL, this.#path, handler);
      });
      return this;
    };
    const { strict, ...optionsWithoutStrict } = options;
    Object.assign(this, optionsWithoutStrict);
    this.getPath = strict ?? true ? options.getPath ?? getPath : getPathNoStrict;
  }
  #clone() {
    const clone = new _Hono({
      router: this.router,
      getPath: this.getPath
    });
    clone.errorHandler = this.errorHandler;
    clone.#notFoundHandler = this.#notFoundHandler;
    clone.routes = this.routes;
    return clone;
  }
  #notFoundHandler = notFoundHandler;
  // Cannot use `#` because it requires visibility at JavaScript runtime.
  errorHandler = errorHandler;
  /**
   * `.route()` allows grouping other Hono instance in routes.
   *
   * @see {@link https://hono.dev/docs/api/routing#grouping}
   *
   * @param {string} path - base Path
   * @param {Hono} app - other Hono instance
   * @returns {Hono} routed Hono instance
   *
   * @example
   * ```ts
   * const app = new Hono()
   * const app2 = new Hono()
   *
   * app2.get("/user", (c) => c.text("user"))
   * app.route("/api", app2) // GET /api/user
   * ```
   */
  route(path, app2) {
    const subApp = this.basePath(path);
    app2.routes.map((r) => {
      let handler;
      if (app2.errorHandler === errorHandler) {
        handler = r.handler;
      } else {
        handler = async (c, next) => (await compose([], app2.errorHandler)(c, () => r.handler(c, next))).res;
        handler[COMPOSED_HANDLER] = r.handler;
      }
      subApp.#addRoute(r.method, r.path, handler, r.basePath);
    });
    return this;
  }
  /**
   * `.basePath()` allows base paths to be specified.
   *
   * @see {@link https://hono.dev/docs/api/routing#base-path}
   *
   * @param {string} path - base Path
   * @returns {Hono} changed Hono instance
   *
   * @example
   * ```ts
   * const api = new Hono().basePath('/api')
   * ```
   */
  basePath(path) {
    const subApp = this.#clone();
    subApp._basePath = mergePath(this._basePath, path);
    return subApp;
  }
  /**
   * `.onError()` handles an error and returns a customized Response.
   *
   * @see {@link https://hono.dev/docs/api/hono#error-handling}
   *
   * @param {ErrorHandler} handler - request Handler for error
   * @returns {Hono} changed Hono instance
   *
   * @example
   * ```ts
   * app.onError((err, c) => {
   *   console.error(`${err}`)
   *   return c.text('Custom Error Message', 500)
   * })
   * ```
   */
  onError = (handler) => {
    this.errorHandler = handler;
    return this;
  };
  /**
   * `.notFound()` allows you to customize a Not Found Response.
   *
   * @see {@link https://hono.dev/docs/api/hono#not-found}
   *
   * @param {NotFoundHandler} handler - request handler for not-found
   * @returns {Hono} changed Hono instance
   *
   * @example
   * ```ts
   * app.notFound((c) => {
   *   return c.text('Custom 404 Message', 404)
   * })
   * ```
   */
  notFound = (handler) => {
    this.#notFoundHandler = handler;
    return this;
  };
  /**
   * `.mount()` allows you to mount applications built with other frameworks into your Hono application.
   *
   * @see {@link https://hono.dev/docs/api/hono#mount}
   *
   * @param {string} path - base Path
   * @param {Function} applicationHandler - other Request Handler
   * @param {MountOptions} [options] - options of `.mount()`
   * @returns {Hono} mounted Hono instance
   *
   * @example
   * ```ts
   * import { Router as IttyRouter } from 'itty-router'
   * import { Hono } from 'hono'
   * // Create itty-router application
   * const ittyRouter = IttyRouter()
   * // GET /itty-router/hello
   * ittyRouter.get('/hello', () => new Response('Hello from itty-router'))
   *
   * const app = new Hono()
   * app.mount('/itty-router', ittyRouter.handle)
   * ```
   *
   * @example
   * ```ts
   * const app = new Hono()
   * // Send the request to another application without modification.
   * app.mount('/app', anotherApp, {
   *   replaceRequest: (req) => req,
   * })
   * ```
   */
  mount(path, applicationHandler, options) {
    let replaceRequest;
    let optionHandler;
    if (options) {
      if (typeof options === "function") {
        optionHandler = options;
      } else {
        optionHandler = options.optionHandler;
        if (options.replaceRequest === false) {
          replaceRequest = (request) => request;
        } else {
          replaceRequest = options.replaceRequest;
        }
      }
    }
    const getOptions = optionHandler ? (c) => {
      const options2 = optionHandler(c);
      return Array.isArray(options2) ? options2 : [options2];
    } : (c) => {
      let executionContext = void 0;
      try {
        executionContext = c.executionCtx;
      } catch {
      }
      return [c.env, executionContext];
    };
    replaceRequest ||= (() => {
      const mergedPath = mergePath(this._basePath, path);
      const pathPrefixLength = mergedPath === "/" ? 0 : mergedPath.length;
      return (request) => {
        const url = new URL(request.url);
        url.pathname = this.getPath(request).slice(pathPrefixLength) || "/";
        return new Request(url, request);
      };
    })();
    const handler = async (c, next) => {
      const res = await applicationHandler(replaceRequest(c.req.raw), ...getOptions(c));
      if (res) {
        return res;
      }
      await next();
    };
    this.#addRoute(METHOD_NAME_ALL, mergePath(path, "*"), handler);
    return this;
  }
  #addRoute(method, path, handler, baseRoutePath) {
    path = mergePath(this._basePath, path);
    const r = {
      basePath: baseRoutePath !== void 0 ? mergePath(this._basePath, baseRoutePath) : this._basePath,
      path,
      method,
      handler
    };
    this.router.add(method, path, [handler, r]);
    this.routes.push(r);
  }
  #handleError(err, c) {
    if (err instanceof Error) {
      return this.errorHandler(err, c);
    }
    throw err;
  }
  #dispatch(request, executionCtx, env, method) {
    if (method === "HEAD") {
      return (async () => new Response(null, await this.#dispatch(request, executionCtx, env, "GET")))();
    }
    const path = this.getPath(request, { env });
    const matchResult = this.router.match(method, path);
    const c = new Context(request, {
      path,
      matchResult,
      env,
      executionCtx,
      notFoundHandler: this.#notFoundHandler
    });
    if (matchResult[0].length === 1) {
      let res;
      try {
        res = matchResult[0][0][0][0](c, async () => {
          c.res = await this.#notFoundHandler(c);
        });
      } catch (err) {
        return this.#handleError(err, c);
      }
      return res instanceof Promise ? res.then(
        (resolved) => resolved || (c.finalized ? c.res : this.#notFoundHandler(c))
      ).catch((err) => this.#handleError(err, c)) : res ?? this.#notFoundHandler(c);
    }
    const composed = compose(matchResult[0], this.errorHandler, this.#notFoundHandler);
    return (async () => {
      try {
        const context = await composed(c);
        if (!context.finalized) {
          throw new Error(
            "Context is not finalized. Did you forget to return a Response object or `await next()`?"
          );
        }
        return context.res;
      } catch (err) {
        return this.#handleError(err, c);
      }
    })();
  }
  /**
   * `.fetch()` will be entry point of your app.
   *
   * @see {@link https://hono.dev/docs/api/hono#fetch}
   *
   * @param {Request} request - request Object of request
   * @param {Env} env - env Object
   * @param {ExecutionContext} executionCtx - context of execution
   * @returns {Response | Promise<Response>} response of request
   *
   */
  fetch = (request, ...rest) => {
    return this.#dispatch(request, rest[1], rest[0], request.method);
  };
  /**
   * `.request()` is a useful method for testing.
   * You can pass a URL or pathname to send a GET request.
   * app will return a Response object.
   * ```ts
   * test('GET /hello is ok', async () => {
   *   const res = await app.request('/hello')
   *   expect(res.status).toBe(200)
   * })
   * ```
   * @see https://hono.dev/docs/api/hono#request
   */
  request = (input, requestInit, Env, executionCtx) => {
    if (input instanceof Request) {
      return this.fetch(requestInit ? new Request(input, requestInit) : input, Env, executionCtx);
    }
    input = input.toString();
    return this.fetch(
      new Request(
        /^https?:\/\//.test(input) ? input : `http://localhost${mergePath("/", input)}`,
        requestInit
      ),
      Env,
      executionCtx
    );
  };
  /**
   * `.fire()` automatically adds a global fetch event listener.
   * This can be useful for environments that adhere to the Service Worker API, such as non-ES module Cloudflare Workers.
   * @deprecated
   * Use `fire` from `hono/service-worker` instead.
   * ```ts
   * import { Hono } from 'hono'
   * import { fire } from 'hono/service-worker'
   *
   * const app = new Hono()
   * // ...
   * fire(app)
   * ```
   * @see https://hono.dev/docs/api/hono#fire
   * @see https://developer.mozilla.org/en-US/docs/Web/API/Service_Worker_API
   * @see https://developers.cloudflare.com/workers/reference/migrate-to-module-workers/
   */
  fire = () => {
    addEventListener("fetch", (event) => {
      event.respondWith(this.#dispatch(event.request, event, void 0, event.request.method));
    });
  };
};

// node_modules/hono/dist/router/utils.js
var createNullObject = () => /* @__PURE__ */ Object.create(null);

// node_modules/hono/dist/router/reg-exp-router/matcher.js
var emptyParam = [];
function match(method, path) {
  const matchers = this.buildAllMatchers();
  const match2 = ((method2, path2) => {
    const matcher = matchers[method2] || matchers[METHOD_NAME_ALL];
    const staticMatch = matcher[2][path2];
    if (staticMatch) {
      return staticMatch;
    }
    const match3 = path2.match(matcher[0]);
    if (!match3) {
      return [[], emptyParam];
    }
    const index = match3.indexOf("", 1);
    return [matcher[1][index], match3];
  });
  this.match = match2;
  return match2(method, path);
}

// node_modules/hono/dist/router/reg-exp-router/node.js
var LABEL_REG_EXP_STR = "[^/]+";
var ONLY_WILDCARD_REG_EXP_STR = ".*";
var TAIL_WILDCARD_REG_EXP_STR = "(?:|/.*)";
var PATH_ERROR = /* @__PURE__ */ Symbol();
var regExpMetaChars = new Set(".\\+*[^]$()");
function compareKey(a, b) {
  if (a.length === 1) {
    return b.length === 1 ? a < b ? -1 : 1 : -1;
  }
  if (b.length === 1) {
    return 1;
  }
  if (a === ONLY_WILDCARD_REG_EXP_STR || a === TAIL_WILDCARD_REG_EXP_STR) {
    return b === TAIL_WILDCARD_REG_EXP_STR ? -1 : 1;
  } else if (b === ONLY_WILDCARD_REG_EXP_STR || b === TAIL_WILDCARD_REG_EXP_STR) {
    return -1;
  }
  if (a === LABEL_REG_EXP_STR) {
    return 1;
  } else if (b === LABEL_REG_EXP_STR) {
    return -1;
  }
  return a.length === b.length ? a < b ? -1 : 1 : b.length - a.length;
}
var Node = class _Node {
  // handler index of a dynamic path, or -1 for a static path terminal
  #index;
  #varIndex;
  #children = createNullObject();
  insert(tokens, index, paramMap, context, isStatic) {
    let node = this;
    for (let i = 0, len = tokens.length; i < len; i++) {
      const token = tokens[i];
      const pattern = token.length === 1 ? token === "*" ? i === len - 1 ? ["", "", ONLY_WILDCARD_REG_EXP_STR] : ["", "", LABEL_REG_EXP_STR] : null : token === "/*" ? ["", "", TAIL_WILDCARD_REG_EXP_STR] : token.match(/^\:([^\{\}]+)(?:\{(.+)\})?$/);
      let nextNode;
      if (pattern) {
        const name = pattern[1];
        let regexpStr = pattern[2] || LABEL_REG_EXP_STR;
        if (name && pattern[2]) {
          if (regexpStr === ".*") {
            throw PATH_ERROR;
          }
          regexpStr = regexpStr.replace(/^\((?!\?:)(?=[^)]+\)$)/, "(?:");
          if (/\((?!\?:)/.test(regexpStr)) {
            throw PATH_ERROR;
          }
          if (regexpStr.length === 1 && regExpMetaChars.has(regexpStr)) {
            throw PATH_ERROR;
          }
        }
        nextNode = node.#children[regexpStr];
        if (!nextNode) {
          if (regexpStr !== ONLY_WILDCARD_REG_EXP_STR && regexpStr !== TAIL_WILDCARD_REG_EXP_STR) {
            for (const k in node.#children) {
              if (
                // a single-char pattern coexists with single-char literals as a literal does
                (regexpStr.length > 1 || k.length > 1) && k !== ONLY_WILDCARD_REG_EXP_STR && k !== TAIL_WILDCARD_REG_EXP_STR
              ) {
                throw PATH_ERROR;
              }
            }
          }
          nextNode = node.#children[regexpStr] = new _Node();
        }
        if (name !== "") {
          nextNode.#varIndex ??= context.varIndex++;
          paramMap.push([name, nextNode.#varIndex]);
        }
      } else {
        nextNode = node.#children[token];
        if (!nextNode) {
          for (const k in node.#children) {
            if (k.length > 1 && k !== ONLY_WILDCARD_REG_EXP_STR && k !== TAIL_WILDCARD_REG_EXP_STR) {
              throw PATH_ERROR;
            }
          }
          nextNode = node.#children[token] = new _Node();
        }
      }
      node = nextNode;
    }
    if (node.#index !== void 0) {
      throw PATH_ERROR;
    }
    node.#index = isStatic ? -1 : index;
  }
  buildRegExpStr() {
    const childKeys = Object.keys(this.#children).sort(compareKey);
    const strList = childKeys.map((k) => {
      const c = this.#children[k];
      const childStr = c.buildRegExpStr();
      return childStr === "" ? "" : (typeof c.#varIndex === "number" ? `(${k})@${c.#varIndex}` : regExpMetaChars.has(k) ? `\\${k}` : k) + childStr;
    }).filter(Boolean);
    if (typeof this.#index === "number" && this.#index !== -1) {
      strList.unshift(`#${this.#index}`);
    }
    if (strList.length === 0) {
      return "";
    }
    if (strList.length === 1) {
      return strList[0];
    }
    return "(?:" + strList.join("|") + ")";
  }
};

// node_modules/hono/dist/router/reg-exp-router/trie.js
var Trie = class {
  #context = { varIndex: 0 };
  #root = new Node();
  #index = 0;
  // dynamic path -> [handler index, param assoc]; static paths are not registered
  paths = createNullObject();
  insert(path, isStatic) {
    if (isStatic) {
      this.#root.insert(path.split(""), 0, [], this.#context, true);
      return;
    }
    const paramAssoc = [];
    const groups = [];
    let markedPath = path;
    for (let i = 0; ; ) {
      let replaced = false;
      markedPath = markedPath.replace(/\{[^}]+\}/g, (m) => {
        const mark = `@\\${i}`;
        groups[i] = [mark, m];
        i++;
        replaced = true;
        return mark;
      });
      if (!replaced) {
        break;
      }
    }
    const tokens = markedPath.match(/(?::[^\/]+)|(?:\/\*$)|./g) || [];
    for (let i = groups.length - 1; i >= 0; i--) {
      const [mark] = groups[i];
      for (let j = tokens.length - 1; j >= 0; j--) {
        if (tokens[j].indexOf(mark) !== -1) {
          tokens[j] = tokens[j].replace(mark, groups[i][1]);
          break;
        }
      }
    }
    this.#root.insert(tokens, this.#index, paramAssoc, this.#context, false);
    this.paths[path] = [this.#index++, paramAssoc];
  }
  buildRegExp() {
    let regexp = this.#root.buildRegExpStr();
    if (regexp === "") {
      return [/^$/, [], []];
    }
    let captureIndex = 0;
    const indexReplacementMap = [];
    const paramReplacementMap = [];
    regexp = regexp.replace(/#(\d+)|@(\d+)|\.\*\$/g, (_, handlerIndex, paramIndex) => {
      if (handlerIndex !== void 0) {
        indexReplacementMap[++captureIndex] = Number(handlerIndex);
        return "$()";
      }
      if (paramIndex !== void 0) {
        paramReplacementMap[Number(paramIndex)] = ++captureIndex;
        return "";
      }
      return "";
    });
    return [new RegExp(`^${regexp}`), indexReplacementMap, paramReplacementMap];
  }
};

// node_modules/hono/dist/router/reg-exp-router/router.js
var wildcardRegExpCache = createNullObject();
function buildWildcardRegExp(path) {
  return wildcardRegExpCache[path] ??= new RegExp(
    `^${path.replace(
      /\/:[^/{}]+(?:\{\[\^\/]\+})?(?=[/{]|$)|\/?\*$|([.\\+*[^\]$()?{}|])/g,
      (match2, metaChar) => metaChar ? `\\${metaChar}` : match2 === "/*" ? TAIL_WILDCARD_REG_EXP_STR : match2 === "*" ? ONLY_WILDCARD_REG_EXP_STR : `/:${LABEL_REG_EXP_STR}`
    )}$`
  );
}
function findMiddleware(middleware, path) {
  for (const k of Object.keys(middleware).sort((a, b) => b.length - a.length)) {
    if (buildWildcardRegExp(k).test(path)) {
      return [...middleware[k]];
    }
  }
  return void 0;
}
var RegExpRouter = class {
  name = "RegExpRouter";
  #middleware;
  #routes;
  #tries;
  constructor() {
    this.#middleware = { [METHOD_NAME_ALL]: createNullObject() };
    this.#routes = { [METHOD_NAME_ALL]: createNullObject() };
    this.#tries = { [METHOD_NAME_ALL]: new Trie() };
  }
  #insertPath(method, path) {
    try {
      this.#tries[method].insert(path, !/\*|\/:/.test(path));
    } catch (e) {
      throw e === PATH_ERROR ? new UnsupportedPathError(path) : e;
    }
  }
  add(method, path, handler) {
    const middleware = this.#middleware;
    const routes = this.#routes;
    if (!middleware) {
      throw new Error(MESSAGE_MATCHER_IS_ALREADY_BUILT);
    }
    if (!middleware[method]) {
      this.#tries[method] = new Trie();
      for (const handlerMap of [middleware, routes]) {
        handlerMap[method] = createNullObject();
        for (const p in handlerMap[METHOD_NAME_ALL]) {
          handlerMap[method][p] = [...handlerMap[METHOD_NAME_ALL][p]];
          this.#insertPath(method, p);
        }
      }
    }
    if (path === "/*") {
      path = "*";
    }
    const methods = method === METHOD_NAME_ALL ? Object.keys(middleware) : [method];
    if (/\*$/.test(path)) {
      const re = buildWildcardRegExp(path);
      for (const m of methods) {
        if (!middleware[m][path]) {
          this.#insertPath(m, path);
          middleware[m][path] = findMiddleware(middleware[m], path) || findMiddleware(middleware[METHOD_NAME_ALL], path) || [];
        }
      }
      for (const handlerMap of [middleware, routes]) {
        for (const m of methods) {
          for (const p in handlerMap[m]) {
            re.test(p) && handlerMap[m][p].push([handler, path]);
          }
        }
      }
      return;
    }
    const paths = checkOptionalParameter(path) || [path];
    for (const path2 of paths) {
      for (const m of methods) {
        if (!routes[m][path2]) {
          this.#insertPath(m, path2);
          routes[m][path2] = findMiddleware(middleware[m], path2) || findMiddleware(middleware[METHOD_NAME_ALL], path2) || [];
        }
        routes[m][path2].push([handler, path2]);
      }
    }
  }
  match = match;
  buildAllMatchers() {
    const matchers = createNullObject();
    for (const method of Object.keys(this.#routes)) {
      matchers[method] = this.#buildMatcher(method);
    }
    this.#middleware = this.#routes = this.#tries = void 0;
    wildcardRegExpCache = createNullObject();
    return matchers;
  }
  #buildMatcher(method) {
    const middleware = this.#middleware[method];
    const routes = this.#routes[method];
    const trie = this.#tries[method];
    const staticMap = createNullObject();
    const handlerData = [];
    const [regexp, indexReplacementMap, paramReplacementMap] = trie.buildRegExp();
    for (const r of [middleware, routes]) {
      for (const path in r) {
        const handlers = r[path];
        const pathData = trie.paths[path];
        if (!pathData) {
          staticMap[path] = [handlers.map(([h]) => [h, createNullObject()]), emptyParam];
          continue;
        }
        handlerData[pathData[0]] = handlers.map(([h, handlerPath]) => [
          h,
          trie.paths[handlerPath][1].reduceRight((map, [key], i) => {
            map[key] = paramReplacementMap[pathData[1][i][1]];
            return map;
          }, createNullObject())
        ]);
      }
    }
    return [regexp, indexReplacementMap.map((i) => handlerData[i]), staticMap];
  }
};

// node_modules/hono/dist/router/smart-router/router.js
var SmartRouter = class {
  name = "SmartRouter";
  #routers = [];
  #routes = [];
  constructor(init) {
    this.#routers = init.routers;
  }
  add(method, path, handler) {
    if (!this.#routes) {
      throw new Error(MESSAGE_MATCHER_IS_ALREADY_BUILT);
    }
    this.#routes.push([method, path, handler]);
  }
  match(method, path) {
    if (!this.#routes) {
      throw new Error("Fatal error");
    }
    const routers = this.#routers;
    const routes = this.#routes;
    const len = routers.length;
    let i = 0;
    let res;
    for (; i < len; i++) {
      const router = routers[i];
      try {
        for (let i2 = 0, len2 = routes.length; i2 < len2; i2++) {
          router.add(...routes[i2]);
        }
        res = router.match(method, path);
      } catch (e) {
        if (e instanceof UnsupportedPathError) {
          continue;
        }
        throw e;
      }
      this.match = router.match.bind(router);
      this.#routers = [router];
      this.#routes = void 0;
      break;
    }
    if (i === len) {
      throw new Error("Fatal error");
    }
    this.name = `SmartRouter + ${this.activeRouter.name}`;
    return res;
  }
  get activeRouter() {
    if (this.#routes || this.#routers.length !== 1) {
      throw new Error("No active router has been determined yet.");
    }
    return this.#routers[0];
  }
};

// node_modules/hono/dist/router/trie-router/node.js
var emptyParams = createNullObject();
var order = 0;
var Node2 = class _Node2 {
  #methods = [];
  #children = createNullObject();
  #patterns = [];
  #pattern;
  #params = emptyParams;
  insert(method, path, handler) {
    let curNode = this;
    const parts = splitRoutingPath(path);
    const possibleKeys = /* @__PURE__ */ new Set();
    let i = 0;
    for (const p of parts) {
      const nextP = parts[++i];
      const pattern = getPattern(p, nextP) || (nextP === void 0 && p && p.indexOf("*") === p.length - 1 ? p : null);
      const isParam = Array.isArray(pattern);
      const key = isParam ? pattern[0] : pattern || p;
      const child = curNode.#children[key] ||= new _Node2();
      if (pattern && !child.#pattern) {
        child.#pattern = pattern;
        curNode.#patterns.push(child);
      }
      curNode = child;
      if (isParam) {
        possibleKeys.add(pattern[1]);
      }
    }
    curNode.#methods.push({
      [method]: {
        handler,
        possibleKeys: [...possibleKeys],
        score: ++order
      }
    });
  }
  #pushHandlerSets(handlerSets, node, method, nodeParams, params) {
    for (let i = 0, len = node.#methods.length; i < len; i++) {
      const m = node.#methods[i];
      const handlerSet = m[method] || m[METHOD_NAME_ALL];
      if (handlerSet) {
        handlerSet.params = createNullObject();
        handlerSets.push(handlerSet);
        for (let i2 = 0, len2 = handlerSet.possibleKeys.length; i2 < len2; i2++) {
          const key = handlerSet.possibleKeys[i2];
          handlerSet.params[key] = params?.[key] && !i2 ? params[key] : nodeParams[key] ?? params?.[key];
        }
      }
    }
  }
  search(method, path) {
    const handlerSets = [];
    this.#params = emptyParams;
    const curNode = this;
    let curNodes = [curNode];
    const parts = splitPath(path);
    const curNodesQueue = [];
    const len = parts.length;
    let partOffsets = null;
    for (let i = 0; i < len; i++) {
      const part = parts[i];
      const isLast = i === len - 1;
      const tempNodes = [];
      for (let j = 0, len2 = curNodes.length; j < len2; j++) {
        const node = curNodes[j];
        const nextNode = node.#children[part];
        if (nextNode) {
          nextNode.#params = node.#params;
          if (isLast) {
            if (nextNode.#children["*"]) {
              this.#pushHandlerSets(handlerSets, nextNode.#children["*"], method, node.#params);
            }
            this.#pushHandlerSets(handlerSets, nextNode, method, node.#params);
          } else {
            tempNodes.push(nextNode);
          }
        }
        for (const child of node.#patterns) {
          const pattern = child.#pattern;
          const params = node.#params === emptyParams ? {} : { ...node.#params };
          if (typeof pattern === "string") {
            if (pattern === "*" || part.startsWith(pattern.slice(0, -1))) {
              this.#pushHandlerSets(handlerSets, child, method, node.#params);
              if (pattern === "*") {
                child.#params = params;
                tempNodes.push(child);
              }
            }
            continue;
          }
          const [, name, matcher] = pattern;
          if (!part && matcher === true) {
            continue;
          }
          if (matcher !== true) {
            if (!partOffsets) {
              partOffsets = [];
              let offset = path[0] === "/" ? 1 : 0;
              for (let p = 0; p < len; p++) {
                partOffsets[p] = offset;
                offset += parts[p].length + 1;
              }
            }
            const restPathString = path.slice(partOffsets[i]);
            const m = matcher.exec(restPathString);
            if (m) {
              params[name] = m[0];
              this.#pushHandlerSets(handlerSets, child, method, node.#params, params);
              if (m[0].length === restPathString.length && child.#children["*"]) {
                this.#pushHandlerSets(
                  handlerSets,
                  child.#children["*"],
                  method,
                  node.#params,
                  params
                );
              }
              for (const _ in child.#children) {
                child.#params = params;
                const componentCount = m[0].match(/\//g)?.length ?? 0;
                const targetCurNodes = curNodesQueue[componentCount] ||= [];
                targetCurNodes.push(child);
                break;
              }
              continue;
            }
          }
          if (matcher === true || matcher.test(part)) {
            params[name] = part;
            if (isLast) {
              this.#pushHandlerSets(handlerSets, child, method, params, node.#params);
              if (child.#children["*"]) {
                this.#pushHandlerSets(
                  handlerSets,
                  child.#children["*"],
                  method,
                  params,
                  node.#params
                );
              }
            } else {
              child.#params = params;
              tempNodes.push(child);
            }
          }
        }
      }
      const shifted = curNodesQueue.shift();
      curNodes = shifted ? tempNodes.concat(shifted) : tempNodes;
    }
    if (handlerSets[1]) {
      handlerSets.sort((a, b) => {
        return a.score - b.score;
      });
    }
    return [handlerSets.map(({ handler, params }) => [handler, params])];
  }
};

// node_modules/hono/dist/router/trie-router/router.js
var TrieRouter = class {
  name = "TrieRouter";
  #node = new Node2();
  add(method, path, handler) {
    for (const result of checkOptionalParameter(path) || [path]) {
      this.#node.insert(method, result, handler);
    }
  }
  match(method, path) {
    return this.#node.search(method, path);
  }
};

// node_modules/hono/dist/hono.js
var Hono2 = class extends Hono {
  /**
   * Creates an instance of the Hono class.
   *
   * @param options - Optional configuration options for the Hono instance.
   */
  constructor(options = {}) {
    super(options);
    this.router = options.router ?? new SmartRouter({
      routers: [new RegExpRouter(), new TrieRouter()]
    });
  }
};

// node_modules/hono/dist/middleware/body-limit/index.js
var ERROR_MESSAGE = "Payload Too Large";
var bodyLimit = (options) => {
  const onError = options.onError || (() => {
    const res = new Response(ERROR_MESSAGE, {
      status: 413
    });
    throw new HTTPException(413, { res });
  });
  const maxSize = options.maxSize;
  return async function bodyLimit2(c, next) {
    if (!c.req.raw.body) {
      return next();
    }
    const hasTransferEncoding = c.req.raw.headers.has("transfer-encoding");
    const hasContentLength = c.req.raw.headers.has("content-length");
    if (hasContentLength && !hasTransferEncoding) {
      const contentLength = parseInt(c.req.raw.headers.get("content-length") || "0", 10);
      return contentLength > maxSize ? onError(c) : next();
    }
    let size = 0;
    const chunks = [];
    const rawReader = c.req.raw.body.getReader();
    for (; ; ) {
      const { done, value } = await rawReader.read();
      if (done) {
        break;
      }
      size += value.length;
      if (size > maxSize) {
        return onError(c);
      }
      chunks.push(value);
    }
    const requestInit = {
      body: new ReadableStream({
        start(controller) {
          for (const chunk of chunks) {
            controller.enqueue(chunk);
          }
          controller.close();
        }
      }),
      duplex: "half"
    };
    c.req.raw = new Request(c.req.raw, requestInit);
    return next();
  };
};

// src/lib/validation.ts
var RELAY_VERSION = "3.3.0";
var API_VERSION = 1;
var CONFIG_SCHEMA_VERSION = 1;
var PART_SIZE = 8 * 1024 * 1024;
var MAX_PART_COUNT = 1e4;
var MAX_TTL_HOURS = 24 * 30;
var MAX_PRESENCE_PEERS = 32;
var MAX_PRESENCE_PAYLOAD = 4096;
var MAX_SIGNAL_PAYLOAD = 8192;
var MAX_HUB_FRAME_BYTES = 16 * 1024;
var MAX_DESKTOP_FRAME_BYTES = 65536;
function isPeerList(value) {
  return Array.isArray(value) && value.length <= MAX_PRESENCE_PEERS && value.every(isSafeId);
}
function isOpaquePayload(value, maxLength) {
  return typeof value === "string" && value.length > 0 && value.length <= maxLength;
}
function isSignalId(value) {
  return typeof value === "string" && /^[A-Za-z0-9_-]{1,64}$/.test(value);
}
function isHex64Key(value) {
  return typeof value === "string" && /^[a-f0-9]{64}$/.test(value);
}
function isDesktopAck(value) {
  return typeof value === "string" && /^ack:[1-9][0-9]{0,17}$/.test(value);
}
function isSafeId(value) {
  return typeof value === "string" && /^[A-Za-z0-9_-]{8,160}$/.test(value);
}
function isTransferId(value) {
  return typeof value === "string" && /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i.test(value);
}
function isFiniteInteger(value, min, max) {
  return typeof value === "number" && Number.isSafeInteger(value) && value >= min && value <= max;
}
function isUploadedPart(value) {
  return typeof value === "object" && value !== null && isFiniteInteger(value.partNumber, 1, MAX_PART_COUNT) && typeof value.etag === "string" && value.etag.length > 0 && value.etag.length <= 256;
}
function isManifest(value) {
  if (typeof value !== "object" || value === null) return false;
  const manifest = value;
  const metadataNonce = manifest.metadataNonce;
  const metadataTag = manifest.metadataTag;
  return manifest.version === 1 && isTransferId(manifest.transferId) && isSafeId(manifest.senderRelayDeviceId) && isSafeId(manifest.receiverRelayDeviceId) && isFiniteInteger(manifest.createdAt, 0, Number.MAX_SAFE_INTEGER) && isFiniteInteger(manifest.expiresAt, 1, Number.MAX_SAFE_INTEGER) && manifest.partSize === PART_SIZE && isFiniteInteger(manifest.partCount, 1, MAX_PART_COUNT) && isFiniteInteger(manifest.ciphertextSize, 16, Number.MAX_SAFE_INTEGER) && manifest.ciphertextSize >= (manifest.partCount - 1) * (PART_SIZE + 16) + 16 && manifest.ciphertextSize <= manifest.partCount * (PART_SIZE + 16) && manifest.encryption === "AES-256-GCM" && isBase64Url(manifest.metadataCiphertext) && manifest.metadataCiphertext.length <= 65536 && typeof metadataNonce === "string" && metadataNonce.length === 16 && typeof metadataTag === "string" && metadataTag.length === 22 && isBase64Url(metadataNonce) && isBase64Url(metadataTag);
}
function isBase64Url(value) {
  return typeof value === "string" && value.length > 0 && /^[A-Za-z0-9_-]+$/.test(value);
}
function ttlHours(envValue) {
  const parsed = Number(envValue);
  return Number.isFinite(parsed) && parsed >= 1 ? Math.min(Math.floor(parsed), MAX_TTL_HOURS) : 168;
}
function safeName(value, fallback) {
  if (typeof value !== "string") return fallback;
  const normalized = value.replace(/[\u0000-\u001f\u007f]/g, "").trim();
  return normalized.length > 0 ? normalized.slice(0, 160) : fallback;
}

// src/lib/auth.ts
function verifyHexKey(request, configured) {
  if (!isHex64Key(configured)) return false;
  const provided = bearerToken(request);
  return provided !== null && isHex64Key(provided) && constantTimeEqual(provided, configured);
}
function bearerToken(request) {
  const value = request.headers.get("Authorization") ?? "";
  if (!value.startsWith("Bearer ")) return null;
  const token = value.slice("Bearer ".length).trim();
  return token.length > 0 ? token : null;
}
function deviceHeader(request) {
  const value = request.headers.get("X-Hinge-Relay-Device")?.trim() ?? "";
  return value.length > 0 ? value : null;
}
async function sha256Hex(value) {
  const bytes = typeof value === "string" ? new TextEncoder().encode(value) : new Uint8Array(value);
  const input = bytes.slice().buffer;
  const digest = await crypto.subtle.digest("SHA-256", input);
  return [...new Uint8Array(digest)].map((byte) => byte.toString(16).padStart(2, "0")).join("");
}
function constantTimeEqual(left, right) {
  const a = new TextEncoder().encode(left);
  const b = new TextEncoder().encode(right);
  let difference = a.length ^ b.length;
  const length = Math.max(a.length, b.length);
  for (let index = 0; index < length; index += 1) {
    difference |= (a[index] ?? 0) ^ (b[index] ?? 0);
  }
  return difference === 0;
}
var MIN_ADMIN_TOKEN_LENGTH = 8;
function verifyAdminToken(request, env) {
  const provided = bearerToken(request);
  const configured = env.RELAY_ADMIN_TOKEN?.trim() ?? "";
  if (configured.length < MIN_ADMIN_TOKEN_LENGTH) return "not_configured";
  if (provided === null || !constantTimeEqual(provided, configured)) return "invalid";
  return "authorized";
}
async function readDevice(env, relayDeviceId) {
  if (!isSafeId(relayDeviceId)) return null;
  const object = await env.BUCKET.get(`devices/${relayDeviceId}.json`);
  if (!object) return null;
  try {
    const device = await object.json();
    return device?.relayDeviceId === relayDeviceId && typeof device.tokenHash === "string" ? device : null;
  } catch {
    return null;
  }
}
async function authenticateDevice(request, env) {
  const relayDeviceId = deviceHeader(request);
  const token = bearerToken(request);
  if (!relayDeviceId || !token || token.length > 256) return null;
  const device = await readDevice(env, relayDeviceId);
  if (!device) return null;
  const tokenHash = await sha256Hex(token);
  return constantTimeEqual(tokenHash, device.tokenHash) ? device : null;
}

// src/lib/r2.ts
var deviceKey = (id) => `devices/${id}.json`;
var transferKey = (sender, id) => `transfers/${sender}/${id}.json`;
var blobKey = (receiver, id) => `blobs/${receiver}/${id}.bin`;
var inboxKey = (receiver, id) => `inbox/${receiver}/${id}.json`;
var receiptKey = (sender, id) => `receipts/${sender}/${id}.json`;
var acknowledgementKey = (receiver, id) => `acknowledgements/${receiver}/${id}.json`;
var inviteKey = (hash) => `invites/${hash}.json`;
var inviteUsedKey = (hash) => `inviteused/${hash}.json`;
var adminTicketKey = (hash) => `admintickets/${hash}.json`;
var adminTicketUsedKey = (hash) => `adminticketused/${hash}.json`;
var adminSessionKey = (hash) => `adminsessions/${hash}.json`;
async function readJson(env, key) {
  const object = await env.BUCKET.get(key);
  if (!object) return null;
  try {
    return await object.json();
  } catch (cause) {
    if (!(cause instanceof SyntaxError)) throw cause;
    return null;
  }
}
async function writeJson(env, key, value) {
  await env.BUCKET.put(key, JSON.stringify(value), {
    httpMetadata: { contentType: "application/json; charset=utf-8" }
  });
}
async function insertJson(env, key, value) {
  return await env.BUCKET.put(key, JSON.stringify(value), {
    httpMetadata: { contentType: "application/json; charset=utf-8" },
    onlyIf: { etagDoesNotMatch: "*" }
  }) !== null;
}
var MAX_PART_SHARDS = 8;
function shardKeys(record) {
  const count = record.partShards ?? 0;
  if (!Number.isInteger(count) || count < 0 || count > MAX_PART_SHARDS) throw new Error("invalid part state");
  return Array.from({ length: count }, (_, index) => `partstates/${record.senderRelayDeviceId}/${record.transferId}/${index}.json`);
}
async function recordPart(env, record, part) {
  const keys = shardKeys(record);
  if (!keys.length) {
    record.parts[String(part.partNumber)] = part.etag;
    await writeJson(env, transferKey(record.senderRelayDeviceId, record.transferId), record);
    return;
  }
  const key = keys[(part.partNumber - 1) % keys.length];
  const parts = await readJson(env, key) ?? {};
  if (parts[String(part.partNumber)] === part.etag) return;
  parts[String(part.partNumber)] = part.etag;
  await writeJson(env, key, parts);
}
async function uploadedParts(env, record) {
  const shards = await Promise.all(shardKeys(record).map((key) => readJson(env, key)));
  const parts = Object.assign({}, record.parts, ...shards);
  return Object.entries(parts).map(([partNumber, etag]) => ({ partNumber: Number(partNumber), etag })).sort((a, b) => a.partNumber - b.partNumber);
}
async function removeTransfer(env, record) {
  await Promise.all(shardKeys(record).map((key) => env.BUCKET.delete(key)));
  await env.BUCKET.delete(transferKey(record.senderRelayDeviceId, record.transferId));
}
async function readTransfer(env, sender, id) {
  return readJson(env, transferKey(sender, id));
}
async function readManifest(env, receiver, id) {
  return readJson(env, inboxKey(receiver, id));
}

// src/lib/hub.ts
function parseHubMessage(raw2) {
  if (typeof raw2 !== "string") return null;
  if (raw2 === "ping") return { type: "ping" };
  if (raw2.length > MAX_HUB_FRAME_BYTES) return null;
  let msg;
  try {
    const parsed = JSON.parse(raw2);
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) return null;
    msg = parsed;
  } catch {
    return null;
  }
  switch (msg.type) {
    case "ping":
      return { type: "ping" };
    case "presence":
      if (!isFiniteInteger(msg.seq, 0, Number.MAX_SAFE_INTEGER) || !isOpaquePayload(msg.payload, MAX_PRESENCE_PAYLOAD)) return null;
      return { type: "presence", seq: msg.seq, payload: msg.payload };
    case "subscribe":
      if (!isPeerList(msg.peers)) return null;
      return { type: "subscribe", peers: [...new Set(msg.peers)] };
    case "query":
      if (!isPeerList(msg.peers)) return null;
      return { type: "query", peers: [...new Set(msg.peers)] };
    case "signal":
      if (!isSafeId(msg.to) || !isSignalId(msg.signalId) || !isOpaquePayload(msg.payload, MAX_SIGNAL_PAYLOAD)) return null;
      return { type: "signal", to: msg.to, signalId: msg.signalId, payload: msg.payload };
    default:
      return null;
  }
}
function buildSnapshotItem(online, record) {
  return {
    online,
    lastSeen: record?.lastSeen ?? null,
    seq: record?.seq ?? null,
    payload: record?.payload ?? null
  };
}
function formatSnapshot(peers) {
  return JSON.stringify({ type: "snapshot", serverTime: Date.now(), peers });
}
function formatPeerUpdate(relayDeviceId, online, record) {
  return JSON.stringify({
    type: "peer_update",
    relayDeviceId,
    online,
    lastSeen: record?.lastSeen ?? Date.now(),
    seq: record?.seq ?? null,
    payload: record?.payload ?? null
  });
}
function formatSignal(from, signalId, payload) {
  return JSON.stringify({ type: "signal", from, signalId, payload, ts: Date.now() });
}
function formatSignalAck(signalId, delivered) {
  return JSON.stringify({ type: "signal_ack", signalId, delivered });
}
function parseQueryPeers(raw2) {
  if (!raw2) return [];
  const peers = raw2.split(",").map((part) => part.trim()).filter(Boolean);
  return isPeerList(peers) ? [...new Set(peers)] : null;
}
function mergePresenceRecord(current, relayDeviceId, seq, payload, now = Date.now()) {
  if (current && seq < current.seq) {
    return { record: { ...current, lastSeen: now }, updated: false };
  }
  return {
    record: { relayDeviceId, lastSeen: now, seq, payload },
    updated: true
  };
}
var PRESENCE_RETENTION_MS = 30 * 24 * 60 * 60 * 1e3;

// src/lib/cleanup.ts
var progressKey = "maintenance/progress.json";
var claims = "maintenance/requests/";
async function claimCleanup(env) {
  const minute = Math.floor(Date.now() / 6e4);
  return insertJson(env, `${claims}${minute}.json`, { minute });
}
async function expireTransfer(env, key, now) {
  const record = await readJson(env, key);
  if (!record) {
    await env.BUCKET.delete(key);
    return;
  }
  if (!Number.isSafeInteger(record.expiresAt)) throw new Error("invalid transfer expiration");
  if (record.expiresAt > now) return;
  if (!record.objectKey && !record.uploadId) {
    await env.BUCKET.delete(key);
    return;
  }
  const { senderRelayDeviceId: sender, receiverRelayDeviceId: receiver, transferId: id } = record;
  if (!isSafeId(sender) || !isSafeId(receiver) || !isTransferId(id) || transferKey(sender, id) !== key || blobKey(receiver, id) !== record.objectKey || !record.uploadId) {
    throw new Error("invalid upload state");
  }
  const manifest = await readManifest(env, receiver, id);
  if (manifest) {
    if (manifest.senderRelayDeviceId !== sender || manifest.transferId !== id || manifest.receiverRelayDeviceId !== receiver) throw new Error("inbox ownership mismatch");
  } else {
    const blob = await env.BUCKET.head(record.objectKey);
    if (blob) {
      if (blob.customMetadata?.relaySender !== sender || blob.customMetadata?.relayTransfer !== id) {
        throw new Error("object ownership mismatch");
      }
      await env.BUCKET.delete(record.objectKey);
    } else {
      try {
        await env.BUCKET.resumeMultipartUpload(record.objectKey, record.uploadId).abort();
      } catch (cause) {
        if (!/NoSuchUpload|upload (?:not found|does not exist)/i.test(String(cause))) throw cause;
      }
    }
  }
  await removeTransfer(env, record);
}
async function expireInbox(env, key, now) {
  const manifest = await readJson(env, key);
  if (isManifest(manifest)) {
    if (manifest.expiresAt > now) return;
    if (inboxKey(manifest.receiverRelayDeviceId, manifest.transferId) !== key) throw new Error("inbox key mismatch");
    await env.BUCKET.delete(blobKey(manifest.receiverRelayDeviceId, manifest.transferId));
  }
  await env.BUCKET.delete(key);
}
async function cleanupExpired(env) {
  const now = Math.floor(Date.now() / 1e3);
  const ttl = ttlHours(env.DEFAULT_TTL_HOURS) * 3600;
  const prior = await readJson(env, progressKey);
  const progress = {};
  let failed = false;
  for (const prefix of ["inbox/", "transfers/", "receipts/", "acknowledgements/", "invites/", "inviteused/", "admintickets/", "adminticketused/", "adminsessions/", "clipboard/", claims]) {
    try {
      const listed = await env.BUCKET.list({
        prefix,
        limit: prefix === "transfers/" ? 8 : 24,
        cursor: prior?.[prefix]
      });
      if (listed.truncated && listed.cursor) progress[prefix] = listed.cursor;
      for (const { key, uploaded } of listed.objects) {
        try {
          if (prefix === "inbox/") await expireInbox(env, key, now);
          else if (prefix === "transfers/") await expireTransfer(env, key, now);
          else if (prefix === "invites/" || prefix === "inviteused/" || prefix === "admintickets/" || prefix === "adminticketused/" || prefix === "adminsessions/") {
            const stored = await readJson(env, key);
            if (!stored || !Number.isFinite(stored.expiresAt) || Number(stored.expiresAt) <= now) {
              await env.BUCKET.delete(key);
            }
          } else if (prefix === "clipboard/" || prefix === claims) {
            const age = prefix === claims ? 120 : 3600;
            if (uploaded.getTime() <= (now - age) * 1e3) await env.BUCKET.delete(key);
          } else {
            const stored = await readJson(env, key);
            const receipt = stored && ("receipt" in stored ? stored.receipt : stored);
            if (!receipt || !Number.isFinite(receipt.deliveredAt) || receipt.deliveredAt + ttl <= now) {
              await env.BUCKET.delete(key);
            }
          }
        } catch {
          failed = true;
        }
      }
    } catch {
      failed = true;
    }
  }
  if (Object.keys(progress).length) await writeJson(env, progressKey, progress);
  else if (prior) await env.BUCKET.delete(progressKey);
  if (failed) throw new Error("Some cleanup operations were deferred to the next sweep");
}

// src/lib/webui.ts
var WEB_UI_CSP = "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'";
var WEB_UI_HTML = `<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Hinge Relay</title>
<style>
:root{color-scheme:light dark;--bg:#f6f7fb;--card:#fff;--text:#18181b;--muted:#636674;--border:#e4e6ee;--primary:#3b5bdb;--ok:#12b886;--warn:#f59f00;--danger:#e03131;--chip:#eef2ff}
@media(prefers-color-scheme:dark){:root{--bg:#0f1117;--card:#171a23;--text:#eceef4;--muted:#9aa0b2;--border:#262b38;--primary:#748ffc;--ok:#20c997;--warn:#fcc419;--danger:#ff6b6b;--chip:#1f2740}}
*{box-sizing:border-box}
body{margin:0;padding:24px 16px;background:var(--bg);color:var(--text);font:14px/1.55 system-ui,-apple-system,"Segoe UI","PingFang SC",sans-serif}
main{max-width:860px;margin:0 auto;display:grid;gap:16px}
.card{background:var(--card);border:1px solid var(--border);border-radius:16px;padding:20px}
h1{margin:0 0 4px;font-size:22px;display:flex;align-items:center;gap:10px}
h2{margin:0 0 12px;font-size:16px}
.muted{color:var(--muted);font-size:13px}
.dot{width:10px;height:10px;border-radius:99px;background:var(--ok);display:inline-block}
.dot.off{background:var(--muted)}
.chips{display:flex;flex-wrap:wrap;gap:6px;margin-top:12px}
.chip{background:var(--chip);color:var(--primary);border-radius:99px;padding:3px 10px;font-size:12px;font-weight:600}
.grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(160px,1fr));gap:12px;margin-top:12px}
.stat{border:1px solid var(--border);border-radius:12px;padding:12px}
.stat b{display:block;font-size:18px;margin-top:2px}
.row{display:flex;flex-wrap:wrap;gap:8px;align-items:center}
input{flex:1;min-width:200px;padding:10px 12px;border-radius:10px;border:1px solid var(--border);background:transparent;color:var(--text);font:inherit}
button{padding:9px 14px;border-radius:10px;border:1px solid var(--border);background:var(--card);color:var(--text);font:inherit;font-weight:600;cursor:pointer}
button.primary{background:var(--primary);border-color:var(--primary);color:#fff}
button.danger{color:var(--danger);border-color:var(--danger)}
button:disabled{opacity:.55;cursor:default}
table{width:100%;border-collapse:collapse;margin-top:8px}
th,td{text-align:left;padding:10px 8px;border-bottom:1px solid var(--border);font-size:13px;vertical-align:middle}
th{color:var(--muted);font-weight:600}
.status{margin-top:10px;font-size:13px;white-space:pre-wrap;word-break:break-all}
.err{color:var(--danger)}
.ok{color:var(--ok)}
.hidden{display:none}
code{font-family:ui-monospace,SFMono-Regular,Consolas,monospace;font-size:12px}
.box{margin-top:10px;padding:10px 12px;border-radius:10px;border:1px solid var(--border);background:var(--bg);word-break:break-all;font:12px/1.5 ui-monospace,Consolas,monospace}
</style>
</head>
<body>
<main>
  <section class="card">
    <h1><span class="dot" id="healthDot"></span> Hinge Relay</h1>
    <div class="muted">\u81EA\u6258\u7BA1\u96F6\u77E5\u8BC6\u52A0\u5BC6\u4E2D\u8F6C\u670D\u52A1 \xB7 \u6587\u4EF6 / \u5B9E\u65F6\u72B6\u6001 / \u4FE1\u4EE4 / \u684C\u9762\u8FDC\u63A7</div>
    <div class="grid">
      <div class="stat"><span class="muted">\u670D\u52A1\u7AEF\u7248\u672C</span><b id="ver">\u68C0\u67E5\u4E2D\u2026</b></div>
      <div class="stat"><span class="muted">\u534F\u8BAE\u7248\u672C</span><b id="apiVer">\u2014</b></div>
      <div class="stat"><span class="muted">\u9ED8\u8BA4\u4FDD\u7559\u671F</span><b id="ttl">\u2014</b></div>
      <div class="stat"><span class="muted">\u670D\u52A1\u5668\u65F6\u95F4</span><b id="srvTime">\u2014</b></div>
    </div>
    <div class="chips" id="caps"></div>
  </section>

  <section class="card">
    <h2>\u7BA1\u7406\u5458\u9762\u677F</h2>
    <div id="loginBox">
      <p class="muted" style="margin:0 0 10px">\u53EF\u76F4\u63A5\u4ECE\u7535\u8111\u6216\u624B\u673A Hinge \u7684\u300C\u8BBE\u7F6E \u2192 Cloud Relay \u2192 \u6253\u5F00\u7BA1\u7406\u9762\u677F\u300D\u4E00\u952E\u514D\u5BC6\u8FDB\u5165\uFF1B\u4E5F\u53EF\u8F93\u5165\u90E8\u7F72\u65F6\u7684 <code>RELAY_ADMIN_TOKEN</code>\u3002\u51ED\u636E\u4EC5\u4FDD\u5B58\u5728\u5F53\u524D\u9875\u9762\u5185\u5B58\u4E2D\uFF0C\u5237\u65B0\u5373\u6E05\u7A7A\u3002</p>
      <div class="row">
        <input id="adminInput" type="password" placeholder="\u7C98\u8D34 RELAY_ADMIN_TOKEN" autocomplete="off">
        <button class="primary" id="unlockBtn">\u89E3\u9501\u7BA1\u7406</button>
      </div>
    </div>
    <div id="adminPanel" class="hidden">
      <div class="row" style="justify-content:space-between;margin-bottom:10px">
        <div class="row">
          <button class="primary" id="refreshBtn">\u5237\u65B0\u8BBE\u5907</button>
          <button id="inviteBtn">\u751F\u6210\u4E00\u6B21\u6027\u6388\u6743\u7801</button>
          <button id="cleanupBtn">\u6E05\u7406\u8FC7\u671F\u5BF9\u8C61</button>
        </div>
        <button id="lockBtn">\u9501\u5B9A\u5E76\u6E05\u7A7A\u4EE4\u724C</button>
      </div>
      <div id="inviteBox" class="hidden">
        <div class="muted">\u53EF\u9009\uFF1A\u586B\u5165\u672C\u5730 <code>Relay \u52A0\u5BC6\u5BC6\u94A5</code>\uFF08\u4EC5\u5728\u6D4F\u89C8\u5668\u5185\u62FC\u88C5\u5B8C\u6574 <code>hinge-relay-setup://v2/</code> \u5BFC\u5165\u5305\uFF0C\u4E0D\u4F1A\u4E0A\u4F20\u5230\u670D\u52A1\u5668\uFF09\uFF1A</div>
        <div class="row" style="margin-top:6px">
          <input id="keyInput" type="password" placeholder="\u53EF\u9009\uFF1A32 \u5B57\u8282 Base64URL \u52A0\u5BC6\u5BC6\u94A5" autocomplete="off">
          <button id="copyInviteBtn">\u590D\u5236\u7ED3\u679C</button>
        </div>
        <div class="box" id="inviteOut"></div>
      </div>
      <div style="overflow-x:auto;margin-top:8px">
        <table>
          <thead><tr><th>\u72B6\u6001</th><th>\u8BBE\u5907</th><th>\u5E73\u53F0 / \u7248\u672C</th><th>\u6CE8\u518C\u65F6\u95F4</th><th>\u64CD\u4F5C</th></tr></thead>
          <tbody id="deviceRows"></tbody>
        </table>
      </div>
    </div>
    <div class="status" id="msg"></div>
  </section>
</main>
<script>
(()=>{
let adminToken="",lastInvite=null;
const $=id=>document.getElementById(id);
const setMsg=(t,cls="")=>{const el=$("msg");el.textContent=t;el.className="status "+cls;};
const fmtTime=s=>s?new Date(s*1000).toLocaleString():"\u2014";
async function api(path,opt={}){
  const headers={"Content-Type":"application/json",...(opt.headers||{})};
  if(adminToken)headers["Authorization"]="Bearer "+adminToken;
  const res=await fetch(path,{...opt,headers});
  if(res.status===204)return null;
  const data=await res.json().catch(()=>({}));
  if(!res.ok)throw new Error(data.error||("HTTP "+res.status));
  return data;
}
async function loadHealth(){
  try{
    const h=await api("/v1/health");
    $("ver").textContent=h.relayVersion||"\u2014";
    $("apiVer").textContent="v"+(h.apiVersion??"\u2014");
    $("ttl").textContent=(h.maxTtlHours??"\u2014")+" \u5C0F\u65F6";
    $("srvTime").textContent=fmtTime(h.serverTime);
    const caps=$("caps");caps.textContent="";
    (h.capabilities||[]).forEach(c=>{const s=document.createElement("span");s.className="chip";s.textContent=c;caps.appendChild(s);});
  }catch(e){
    $("healthDot").className="dot off";
    $("ver").textContent="\u5F02\u5E38";
    setMsg("\u65E0\u6CD5\u8BFB\u53D6 /v1/health\uFF1A"+e.message,"err");
  }
}
function renderDevices(items){
  const tb=$("deviceRows");tb.textContent="";
  if(!items.length){
    const tr=document.createElement("tr"),td=document.createElement("td");
    td.colSpan=5;td.className="muted";td.textContent="\u6682\u65E0\u5DF2\u6CE8\u518C\u8BBE\u5907";tr.appendChild(td);tb.appendChild(tr);return;
  }
  items.forEach(d=>{
    const tr=document.createElement("tr");
    const st=document.createElement("td");
    const dot=document.createElement("span");dot.className="dot"+(d.online?"":" off");
    st.appendChild(dot);st.appendChild(document.createTextNode(d.online?" \u5728\u7EBF":" \u79BB\u7EBF"));
    const nm=document.createElement("td");nm.textContent=d.name||"Hinge device";
    const idSub=document.createElement("div");idSub.className="muted";
    const code=document.createElement("code");code.textContent=(d.relayDeviceId||"").slice(0,12)+"\u2026";idSub.appendChild(code);nm.appendChild(idSub);
    const pf=document.createElement("td");pf.textContent=(d.platform||"?")+" \xB7 "+(d.clientVersion||"?");
    const tm=document.createElement("td");tm.textContent=fmtTime(d.registeredAt);
    const op=document.createElement("td");
    const btn=document.createElement("button");btn.className="danger";btn.textContent="\u540A\u9500";
    btn.onclick=async()=>{
      if(!confirm("\u786E\u8BA4\u540A\u9500\u8BBE\u5907\u300C"+(d.name||d.relayDeviceId)+"\u300D\uFF1F\u540A\u9500\u540E\u5176\u4EE4\u724C\u7ACB\u5373\u5931\u6548\u3002"))return;
      try{await api("/v1/admin/devices/"+encodeURIComponent(d.relayDeviceId),{method:"DELETE"});setMsg("\u5DF2\u540A\u9500\u8BBE\u5907\u3002","ok");await loadDevices();}
      catch(e){setMsg("\u540A\u9500\u5931\u8D25\uFF1A"+e.message,"err");}
    };
    op.appendChild(btn);
    tr.append(st,nm,pf,tm,op);tb.appendChild(tr);
  });
}
async function loadDevices(){
  const data=await api("/v1/admin/devices");
  renderDevices(data.items||[]);
}
function b64url(str){
  const bytes=new TextEncoder().encode(str);let bin="";
  bytes.forEach(b=>bin+=String.fromCharCode(b));
  return btoa(bin).replace(/\\+/g,"-").replace(/\\//g,"_").replace(/=+$/,"");
}
function updateInviteOut(){
  if(!lastInvite)return;
  const k=$("keyInput").value.trim();
  const exp=fmtTime(lastInvite.expiresAt);
  if(k){
    const bundle="hinge-relay-setup://v2/"+b64url(JSON.stringify({endpoint:location.origin,key:k,inviteCode:lastInvite.inviteCode,expiresAt:lastInvite.expiresAt}));
    $("inviteOut").textContent=bundle;
  }else{
    $("inviteOut").textContent="\u6388\u6743\u7801\uFF08\u6709\u6548\u671F\u81F3 "+exp+"\uFF0C\u5355\u6B21\u4F7F\u7528\uFF09\uFF1A\\n"+lastInvite.inviteCode;
  }
}
$("unlockBtn").onclick=async()=>{
  const v=$("adminInput").value.trim();if(!v)return setMsg("\u8BF7\u8F93\u5165 RELAY_ADMIN_TOKEN","err");
  adminToken=v;
  try{
    await loadDevices();
    $("adminInput").value="";$("loginBox").classList.add("hidden");$("adminPanel").classList.remove("hidden");
    setMsg("\u5DF2\u89E3\u9501\u7BA1\u7406\u9762\u677F\u3002","ok");
  }catch(e){adminToken="";setMsg("\u89E3\u9501\u5931\u8D25\uFF1A"+e.message,"err");}
};
$("refreshBtn").onclick=async()=>{try{await loadDevices();setMsg("\u8BBE\u5907\u5217\u8868\u5DF2\u5237\u65B0\u3002","ok");}catch(e){setMsg(e.message,"err");}};
$("inviteBtn").onclick=async()=>{
  try{
    lastInvite=await api("/v1/admin/invites",{method:"POST",body:JSON.stringify({ttlSeconds:600})});
    $("inviteBox").classList.remove("hidden");updateInviteOut();
    setMsg("\u5DF2\u751F\u6210\u4E00\u6B21\u6027\u6388\u6743\u7801\uFF0810 \u5206\u949F\u6709\u6548\u3001\u4EC5\u53EF\u4F7F\u7528\u4E00\u6B21\uFF09\u3002","ok");
  }catch(e){setMsg("\u751F\u6210\u5931\u8D25\uFF1A"+e.message,"err");}
};
$("keyInput").oninput=updateInviteOut;
$("copyInviteBtn").onclick=async()=>{
  try{await navigator.clipboard.writeText($("inviteOut").textContent);setMsg("\u5DF2\u590D\u5236\u5230\u526A\u8D34\u677F\u3002","ok");}
  catch{setMsg("\u590D\u5236\u5931\u8D25\uFF0C\u8BF7\u624B\u52A8\u5168\u9009\u590D\u5236\u3002","err");}
};
$("cleanupBtn").onclick=async()=>{
  try{await api("/v1/admin/cleanup",{method:"POST"});setMsg("\u5DF2\u6267\u884C\u4E00\u8F6E\u8FC7\u671F\u5BF9\u8C61\u6E05\u7406\u3002","ok");}
  catch(e){setMsg("\u6E05\u7406\u5931\u8D25\uFF1A"+e.message,"err");}
};
$("lockBtn").onclick=()=>{
  adminToken="";lastInvite=null;$("keyInput").value="";$("deviceRows").textContent="";
  $("inviteBox").classList.add("hidden");$("adminPanel").classList.add("hidden");$("loginBox").classList.remove("hidden");
  setMsg("\u5DF2\u9501\u5B9A\u5E76\u6E05\u7A7A\u5185\u5B58\u4E2D\u7684\u4EE4\u724C\u3002");
};
async function tryTicketLogin(){
  const m=/^#ticket=([A-Za-z0-9_-]{32,128})$/.exec(location.hash||"");
  if(!m)return;
  history.replaceState(null,"",location.pathname+location.search);
  setMsg("\u6B63\u5728\u4F7F\u7528 Hinge \u4E00\u6B21\u6027\u7968\u636E\u767B\u5F55\u7BA1\u7406\u9762\u677F\u2026");
  try{
    const res=await fetch("/v1/admin/exchange",{method:"POST",headers:{"Authorization":"Bearer "+m[1]}});
    const data=await res.json().catch(()=>({}));
    if(!res.ok||!data.sessionToken)throw new Error(data.error||("HTTP "+res.status));
    adminToken=data.sessionToken;
    await loadDevices();
    $("loginBox").classList.add("hidden");$("adminPanel").classList.remove("hidden");
    setMsg("\u5DF2\u901A\u8FC7 Hinge \u4E00\u952E\u514D\u5BC6\u8FDB\u5165\u7BA1\u7406\u9762\u677F\uFF0830 \u5206\u949F\u6709\u6548\uFF09\u3002","ok");
  }catch(e){adminToken="";setMsg("\u4E00\u6B21\u6027\u7968\u636E\u767B\u5F55\u5931\u8D25\uFF1A"+e.message,"err");}
}
loadHealth();
tryTicketLogin();
})();
<\/script>
</body>
</html>
`;

// src/index.ts
var app = new Hono2();
function json(c, body, status = 200) {
  return c.json(body, status);
}
function error(c, message, status) {
  return json(c, { error: message }, status);
}
app.get("/", (c) => c.html(WEB_UI_HTML, 200, {
  "Cache-Control": "no-store",
  "Content-Security-Policy": WEB_UI_CSP,
  "X-Content-Type-Options": "nosniff",
  "Referrer-Policy": "no-referrer"
}));
app.use("/v1/*", async (c, next) => {
  if (c.req.method === "OPTIONS") c.res = new Response(null, { status: 204 });
  else await next();
  const headers = c.res.headers;
  headers.set("Cache-Control", "no-store");
  headers.set("Access-Control-Allow-Origin", "*");
  headers.set("Access-Control-Allow-Headers", "Authorization, Content-Type, X-Hinge-Relay-Device");
  headers.set("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS");
});
var jsonLimit = (maxSize) => bodyLimit({
  maxSize,
  onError: (c) => c.json({ error: "JSON request too large" }, 413)
});
var smallBody = jsonLimit(16 * 1024);
app.use("/v1/register", smallBody);
app.use("/v1/register/invite", smallBody);
app.use("/v1/invites", smallBody);
app.use("/v1/admin/invites", smallBody);
app.use("/v1/transfers", smallBody);
app.use("/v1/transfers/:transferId/complete", jsonLimit(4 * 1024 * 1024));
app.onError((cause, c) => {
  if (/\b429\b|too many requests|rate limit/i.test(cause.message)) {
    c.header("Retry-After", "5");
    return error(c, "storage temporarily rate limited", 429);
  }
  return error(c, "relay operation failed", 500);
});
app.get("/v1/health", (c) => {
  const capabilities = c.env.RELAY_CAPABILITIES ? c.env.RELAY_CAPABILITIES.split(",").map((s) => s.trim()).filter(Boolean) : c.env.HUB ? ["files-v1", "presence-v1", "signal-v1", "desktop-v1", "invite-v1", "admin-ui-v1"] : ["files-v1", "invite-v1", "admin-ui-v1"];
  return json(c, {
    service: "hinge-relay",
    relayVersion: RELAY_VERSION,
    apiVersion: API_VERSION,
    configSchemaVersion: CONFIG_SCHEMA_VERSION,
    serverTime: Math.floor(Date.now() / 1e3),
    maxTtlHours: ttlHours(c.env.DEFAULT_TTL_HOURS),
    capabilities
  });
});
app.get("/v1/presence", async (c) => {
  const device = await authenticateDevice(c.req.raw, c.env);
  if (!device) return error(c, "device authentication failed", 401);
  if (!c.env.HUB) return error(c, "presence not supported on this deployment", 404);
  const peers = parseQueryPeers(c.req.query("peers"));
  if (peers === null) return error(c, "invalid peers query", 422);
  const hub = c.env.HUB.get(c.env.HUB.idFromName("hub"));
  return hub.fetch(`https://hub.internal/internal/presence?peers=${encodeURIComponent(peers.join(","))}`, {
    headers: { "X-Hinge-Internal-Device": device.relayDeviceId }
  });
});
app.post("/v1/maintenance/cleanup", async (c) => {
  const secret = c.env.RELAY_CLEANUP_TOKEN?.trim() ?? "";
  if (secret.length < 32 || secret === c.env.RELAY_ADMIN_TOKEN?.trim()) return error(c, "not found", 404);
  const token = bearerToken(c.req.raw);
  if (!token || !constantTimeEqual(token, secret)) return error(c, "maintenance authentication failed", 401);
  if (!await claimCleanup(c.env)) {
    c.header("Retry-After", "60");
    return error(c, "cleanup already requested", 429);
  }
  await cleanupExpired(c.env);
  return json(c, { ok: true });
});
async function registerNewDevice(c, body) {
  const relayDeviceId = body?.relayDeviceId;
  if (!isSafeId(relayDeviceId)) return error(c, "invalid relayDeviceId", 422);
  const now = Math.floor(Date.now() / 1e3);
  const tokenBytes = crypto.getRandomValues(new Uint8Array(32));
  const token = base64Url(tokenBytes);
  const record = {
    version: 1,
    relayDeviceId,
    tokenHash: await sha256Hex(token),
    name: safeName(body.name, "Hinge device"),
    platform: safeName(body.platform, "unknown"),
    clientVersion: safeName(body.clientVersion, "unknown"),
    registeredAt: now,
    lastSeen: now
  };
  await writeJson(c.env, deviceKey(relayDeviceId), record);
  return json(c, { relayDeviceId, deviceToken: token, apiVersion: API_VERSION });
}
app.post("/v1/register", async (c) => {
  const adminAuth = verifyAdminToken(c.req.raw, c.env);
  if (adminAuth === "not_configured") {
    return json(c, {
      error: `RELAY_ADMIN_TOKEN is not configured or is shorter than ${MIN_ADMIN_TOKEN_LENGTH} characters. Configure the deployment secret and restart or redeploy.`,
      code: "admin_token_not_configured"
    }, 503);
  }
  if (adminAuth === "invalid") {
    return json(c, {
      error: "Admin token is missing or incorrect. Check the Relay URL, confirm the saved secret is active, and paste its exact value.",
      code: "admin_auth_failed"
    }, 401);
  }
  let body;
  try {
    body = await c.req.json();
  } catch {
    return error(c, "invalid JSON body", 400);
  }
  return registerNewDevice(c, body);
});
async function requireAdmin(c) {
  const token = bearerToken(c.req.raw);
  if (token && token.length >= 32 && token.length <= 128) {
    const hash = await sha256Hex(token);
    const session = await readJson(c.env, adminSessionKey(hash));
    if (session && session.version === 1 && Number.isFinite(session.expiresAt) && session.expiresAt > Math.floor(Date.now() / 1e3)) {
      return null;
    }
  }
  const adminAuth = verifyAdminToken(c.req.raw, c.env);
  if (adminAuth === "not_configured") {
    return json(c, {
      error: `RELAY_ADMIN_TOKEN is not configured or is shorter than ${MIN_ADMIN_TOKEN_LENGTH} characters. Configure the deployment secret and restart or redeploy.`,
      code: "admin_token_not_configured"
    }, 503);
  }
  if (adminAuth === "invalid") {
    return json(c, {
      error: "Admin token is missing or incorrect. Check the Relay URL, confirm the saved secret is active, and paste its exact value.",
      code: "admin_auth_failed"
    }, 401);
  }
  return null;
}
app.post("/v1/admin/web-ticket", async (c) => {
  const device = await authenticateDevice(c.req.raw, c.env);
  if (!device) return error(c, "device authentication failed", 401);
  const now = Math.floor(Date.now() / 1e3);
  const expiresAt = now + 120;
  const ticket = base64Url(crypto.getRandomValues(new Uint8Array(32)));
  const hash = await sha256Hex(ticket);
  await writeJson(c.env, adminTicketKey(hash), {
    version: 1,
    createdBy: device.relayDeviceId,
    createdAt: now,
    expiresAt
  });
  return json(c, { ticket, expiresAt });
});
app.post("/v1/admin/exchange", async (c) => {
  const ticket = bearerToken(c.req.raw);
  if (!ticket || ticket.length < 32 || ticket.length > 128) {
    return json(c, { error: "Web login ticket is missing or invalid.", code: "ticket_invalid" }, 401);
  }
  const hash = await sha256Hex(ticket);
  const record = await readJson(c.env, adminTicketKey(hash));
  if (!record || record.version !== 1 || !Number.isFinite(record.expiresAt)) {
    return json(c, { error: "Web login ticket not found or already used.", code: "ticket_invalid" }, 401);
  }
  const now = Math.floor(Date.now() / 1e3);
  if (record.expiresAt <= now) {
    await c.env.BUCKET.delete(adminTicketKey(hash));
    return json(c, { error: "Web login ticket has expired. Re-open from Hinge.", code: "ticket_expired" }, 410);
  }
  const claimed = await insertJson(c.env, adminTicketUsedKey(hash), { usedAt: now, expiresAt: record.expiresAt });
  if (!claimed) {
    return json(c, { error: "Web login ticket has already been used.", code: "ticket_used" }, 409);
  }
  await c.env.BUCKET.delete(adminTicketKey(hash));
  const sessionToken = base64Url(crypto.getRandomValues(new Uint8Array(32)));
  const sessionExpiresAt = now + 1800;
  await writeJson(c.env, adminSessionKey(await sha256Hex(sessionToken)), {
    version: 1,
    expiresAt: sessionExpiresAt
  });
  return json(c, { sessionToken, expiresAt: sessionExpiresAt });
});
async function issueInvite(c, createdBy) {
  let body = {};
  try {
    const raw2 = await c.req.text();
    if (raw2.trim().length > 0) body = JSON.parse(raw2);
  } catch {
    return error(c, "invalid JSON body", 400);
  }
  const requested = typeof body.ttlSeconds === "number" && Number.isFinite(body.ttlSeconds) ? Math.floor(body.ttlSeconds) : 600;
  const ttlSeconds = Math.min(Math.max(requested, 60), 1800);
  const now = Math.floor(Date.now() / 1e3);
  const expiresAt = now + ttlSeconds;
  const inviteCode = base64Url(crypto.getRandomValues(new Uint8Array(32)));
  const hash = await sha256Hex(inviteCode);
  await writeJson(c.env, inviteKey(hash), {
    version: 1,
    createdBy,
    createdAt: now,
    expiresAt
  });
  return json(c, { inviteCode, expiresAt });
}
app.get("/v1/admin/devices", async (c) => {
  const denied = await requireAdmin(c);
  if (denied) return denied;
  const listed = await c.env.BUCKET.list({ prefix: "devices/", limit: 100 });
  const rawDevices = [];
  for (const obj of listed.objects) {
    const id = obj.key.replace(/^devices\//, "").replace(/\.json$/, "");
    if (!isSafeId(id)) continue;
    const device = await readDevice(c.env, id);
    if (!device) continue;
    rawDevices.push(device);
  }
  let onlineMap = {};
  if (c.env.HUB && rawDevices.length > 0) {
    try {
      const peers = rawDevices.slice(0, 32).map((d) => d.relayDeviceId).join(",");
      const hub = c.env.HUB.get(c.env.HUB.idFromName("hub"));
      const res = await hub.fetch(`https://hub.internal/internal/presence?peers=${encodeURIComponent(peers)}`, {
        headers: { "X-Hinge-Internal-Device": rawDevices[0].relayDeviceId }
      });
      if (res.ok) {
        const data = await res.json();
        onlineMap = data.peers ?? {};
      }
    } catch {
    }
  }
  const items = rawDevices.map((d) => ({
    relayDeviceId: d.relayDeviceId,
    name: d.name,
    platform: d.platform,
    clientVersion: d.clientVersion,
    registeredAt: d.registeredAt,
    lastSeen: onlineMap[d.relayDeviceId]?.lastSeen ?? d.lastSeen * 1e3,
    online: onlineMap[d.relayDeviceId]?.online === true
  }));
  return json(c, { items });
});
app.delete("/v1/admin/devices/:relayDeviceId", async (c) => {
  const denied = await requireAdmin(c);
  if (denied) return denied;
  const id = c.req.param("relayDeviceId");
  if (!isSafeId(id)) return error(c, "invalid relayDeviceId", 422);
  await c.env.BUCKET.delete(deviceKey(id));
  return new Response(null, { status: 204 });
});
app.post("/v1/admin/invites", async (c) => {
  const denied = await requireAdmin(c);
  if (denied) return denied;
  return issueInvite(c, "admin-ui");
});
app.post("/v1/admin/cleanup", async (c) => {
  const denied = await requireAdmin(c);
  if (denied) return denied;
  if (!await claimCleanup(c.env)) {
    c.header("Retry-After", "60");
    return error(c, "cleanup already requested", 429);
  }
  await cleanupExpired(c.env);
  return json(c, { ok: true });
});
app.post("/v1/invites", async (c) => {
  const issuer = await authenticateDevice(c.req.raw, c.env);
  if (!issuer) return error(c, "device authentication failed", 401);
  return issueInvite(c, issuer.relayDeviceId);
});
app.post("/v1/register/invite", async (c) => {
  const inviteCode = bearerToken(c.req.raw);
  if (!inviteCode || inviteCode.length < 32 || inviteCode.length > 128) {
    return json(c, { error: "Invite code is missing or invalid.", code: "invite_invalid" }, 401);
  }
  let body;
  try {
    body = await c.req.json();
  } catch {
    return error(c, "invalid JSON body", 400);
  }
  if (!isSafeId(body?.relayDeviceId)) return error(c, "invalid relayDeviceId", 422);
  const hash = await sha256Hex(inviteCode);
  const invite = await readJson(c.env, inviteKey(hash));
  if (!invite || invite.version !== 1 || !Number.isFinite(invite.expiresAt)) {
    return json(c, { error: "Invite code not found or already used.", code: "invite_invalid" }, 401);
  }
  const now = Math.floor(Date.now() / 1e3);
  if (invite.expiresAt <= now) {
    await c.env.BUCKET.delete(inviteKey(hash));
    return json(c, { error: "Invite code has expired. Generate a new authorization code on an already-registered device.", code: "invite_expired" }, 410);
  }
  const claimed = await insertJson(c.env, inviteUsedKey(hash), { usedAt: now, expiresAt: invite.expiresAt });
  if (!claimed) {
    return json(c, { error: "Invite code has already been used.", code: "invite_used" }, 409);
  }
  await c.env.BUCKET.delete(inviteKey(hash));
  return registerNewDevice(c, body);
});
app.get("/v1/devices/:relayDeviceId", async (c) => {
  const sender = await authenticateDevice(c.req.raw, c.env);
  if (!sender) return error(c, "device authentication failed", 401);
  const relayDeviceId = c.req.param("relayDeviceId");
  if (!isSafeId(relayDeviceId)) return error(c, "invalid relayDeviceId", 422);
  const target = await readDevice(c.env, relayDeviceId);
  return json(c, { registered: target !== null });
});
async function sessionResponse(c, record, receiver, count, expiresAt) {
  if (record.receiverRelayDeviceId !== receiver || record.partCount !== count || record.expiresAt !== expiresAt) {
    return error(c, "transfer id collision", 409);
  }
  if (record.expiresAt <= Math.floor(Date.now() / 1e3)) return error(c, "transfer expired", 410);
  if (await c.env.BUCKET.head(inboxKey(receiver, record.transferId)) || await c.env.BUCKET.head(acknowledgementKey(receiver, record.transferId))) {
    return error(c, "transfer already completed", 409);
  }
  return json(c, {
    transferId: record.transferId,
    uploadId: record.uploadId,
    partSize: record.partSize,
    partCount: record.partCount,
    expiresAt: record.expiresAt,
    createdAt: record.createdAt,
    uploadedParts: await uploadedParts(c.env, record)
  });
}
app.post("/v1/transfers", async (c) => {
  const sender = await authenticateDevice(c.req.raw, c.env);
  if (!sender) return error(c, "device authentication failed", 401);
  let body;
  try {
    body = await c.req.json();
  } catch {
    return error(c, "invalid JSON body", 400);
  }
  if (!body) return error(c, "invalid transfer metadata", 422);
  const transferId = body.transferId;
  const receiver = body.receiverRelayDeviceId;
  const partCount = body.partCount;
  const expiresAt = body.expiresAt;
  if (!isTransferId(transferId) || !isSafeId(receiver) || body.partSize !== PART_SIZE || !isFiniteInteger(partCount, 1, MAX_PART_COUNT) || !isFiniteInteger(expiresAt, 1, Number.MAX_SAFE_INTEGER)) {
    return error(c, "invalid transfer metadata", 422);
  }
  if (!await readDevice(c.env, receiver)) return error(c, "receiver is not registered", 404);
  const existing = await readTransfer(c.env, sender.relayDeviceId, transferId);
  if (existing) return sessionResponse(c, existing, receiver, partCount, expiresAt);
  const now = Math.floor(Date.now() / 1e3);
  if (expiresAt <= now) return error(c, "transfer expired", 410);
  if (expiresAt > now + ttlHours(c.env.DEFAULT_TTL_HOURS) * 3600) return error(c, "expiry exceeds server TTL", 422);
  if (await readManifest(c.env, receiver, transferId) || await readJson(c.env, acknowledgementKey(receiver, transferId)) || await c.env.BUCKET.head(blobKey(receiver, transferId))) {
    return error(c, "transfer already completed or id in use", 409);
  }
  const objectKey = blobKey(receiver, transferId);
  const upload = await c.env.BUCKET.createMultipartUpload(objectKey, {
    httpMetadata: { contentType: "application/octet-stream" },
    customMetadata: { relaySender: sender.relayDeviceId, relayTransfer: transferId }
  });
  const record = {
    version: 1,
    transferId,
    senderRelayDeviceId: sender.relayDeviceId,
    receiverRelayDeviceId: receiver,
    objectKey,
    uploadId: upload.uploadId,
    partSize: PART_SIZE,
    partCount,
    expiresAt,
    createdAt: now,
    parts: {},
    partShards: Math.min(partCount, MAX_PART_SHARDS)
  };
  if (!await insertJson(c.env, transferKey(sender.relayDeviceId, transferId), record)) {
    await upload.abort();
    const winner = await readTransfer(c.env, sender.relayDeviceId, transferId);
    if (!winner) return error(c, "transfer already completed", 409);
    return sessionResponse(c, winner, receiver, partCount, expiresAt);
  }
  return json(c, {
    transferId,
    uploadId: upload.uploadId,
    partSize: PART_SIZE,
    partCount,
    createdAt: now,
    expiresAt,
    uploadedParts: []
  });
});
app.put("/v1/transfers/:transferId/parts/:partNumber", async (c) => {
  const sender = await authenticateDevice(c.req.raw, c.env);
  if (!sender) return error(c, "device authentication failed", 401);
  const transferId = c.req.param("transferId");
  const partNumber = Number(c.req.param("partNumber"));
  if (!isTransferId(transferId) || !isFiniteInteger(partNumber, 1, MAX_PART_COUNT)) return error(c, "invalid part", 422);
  const record = await readTransfer(c.env, sender.relayDeviceId, transferId);
  if (!record) return error(c, "transfer not found", 404);
  if (partNumber > record.partCount) return error(c, "part is outside transfer", 422);
  if (Math.floor(Date.now() / 1e3) >= record.expiresAt) return error(c, "transfer expired", 410);
  const uploadId = c.req.query("uploadId");
  if (!uploadId || uploadId !== record.uploadId) return error(c, "invalid upload id", 422);
  const length = Number(c.req.header("Content-Length") ?? "0");
  if (!Number.isSafeInteger(length) || length > record.partSize + 16 || length < 16 || partNumber < record.partCount && length !== record.partSize + 16) {
    return error(c, "invalid encrypted part size", 413);
  }
  if (!c.req.raw.body) return error(c, "missing request body", 400);
  const upload = c.env.BUCKET.resumeMultipartUpload(record.objectKey, record.uploadId);
  const uploaded = await upload.uploadPart(partNumber, c.req.raw.body);
  if (!isUploadedPart(uploaded) || uploaded.partNumber !== partNumber) return error(c, "invalid stored part", 500);
  await recordPart(c.env, record, uploaded);
  return json(c, { partNumber: uploaded.partNumber, etag: uploaded.etag });
});
app.post("/v1/transfers/:transferId/complete", async (c) => {
  const sender = await authenticateDevice(c.req.raw, c.env);
  if (!sender) return error(c, "device authentication failed", 401);
  const transferId = c.req.param("transferId");
  if (!isTransferId(transferId)) return error(c, "invalid transfer id", 422);
  const record = await readTransfer(c.env, sender.relayDeviceId, transferId);
  let body;
  try {
    body = await c.req.json();
  } catch {
    return error(c, "invalid JSON body", 400);
  }
  const manifest = body?.manifest;
  const rawParts = body?.parts;
  if (!isManifest(manifest) || Object.keys(manifest).length !== 13 || manifest.transferId !== transferId || manifest.senderRelayDeviceId !== sender.relayDeviceId) {
    return error(c, "invalid completion manifest", 422);
  }
  const acknowledged = await readJson(
    c.env,
    acknowledgementKey(manifest.receiverRelayDeviceId, transferId)
  );
  if (acknowledged) {
    if (!sameManifest(acknowledged.manifest, manifest)) return error(c, "completion manifest changed", 409);
    if (acknowledged.receipt.deliveredAt + ttlHours(c.env.DEFAULT_TTL_HOURS) * 3600 <= Date.now() / 1e3) {
      return error(c, "acknowledgement expired", 410);
    }
    return json(c, { transferId, status: "delivered" });
  }
  if (manifest.expiresAt <= Math.floor(Date.now() / 1e3)) return error(c, "transfer expired", 410);
  const published = await readManifest(c.env, manifest.receiverRelayDeviceId, transferId);
  if (published) {
    if (!sameManifest(published, manifest)) return error(c, "completion manifest changed", 409);
    return json(c, { transferId, status: "stored" });
  }
  if (!record) return error(c, "transfer not found", 404);
  if (manifest.receiverRelayDeviceId !== record.receiverRelayDeviceId || body.uploadId !== void 0 && body.uploadId !== record.uploadId || manifest.partSize !== record.partSize || manifest.partCount !== record.partCount || !Array.isArray(rawParts) || rawParts.length !== record.partCount || manifest.expiresAt !== record.expiresAt) {
    return error(c, "invalid completion manifest", 422);
  }
  const parts = rawParts.filter(isUploadedPart);
  if (parts.length !== rawParts.length) {
    return error(c, "invalid completed parts", 422);
  }
  parts.sort((a, b) => a.partNumber - b.partNumber);
  const saved = await uploadedParts(c.env, record);
  if (saved.length !== parts.length || parts.some((part, index) => part.partNumber !== index + 1 || saved[index].partNumber !== part.partNumber || saved[index].etag !== part.etag)) {
    return error(c, "part etag mismatch", 422);
  }
  let object = await c.env.BUCKET.head(record.objectKey);
  if (object && (object.customMetadata?.relaySender !== sender.relayDeviceId || object.customMetadata?.relayTransfer !== transferId)) {
    return error(c, "completed object identity mismatch", 409);
  }
  if (!object) {
    const upload = c.env.BUCKET.resumeMultipartUpload(record.objectKey, record.uploadId);
    object = await upload.complete(parts);
  }
  if (!object) return error(c, "completed object is missing", 500);
  if (object.size !== manifest.ciphertextSize) return error(c, "completed object size mismatch", 422);
  if (manifest.expiresAt <= Math.floor(Date.now() / 1e3)) return error(c, "transfer expired", 410);
  if (!await insertJson(c.env, inboxKey(record.receiverRelayDeviceId, transferId), manifest)) {
    const winner = await readManifest(c.env, record.receiverRelayDeviceId, transferId);
    if (!winner || !sameManifest(winner, manifest)) return error(c, "completion manifest changed", 409);
  }
  await removeTransfer(c.env, record).catch(() => console.warn("transfer cleanup deferred"));
  return json(c, { transferId, status: "stored" });
});
app.get("/v1/inbox", async (c) => {
  const receiver = await authenticateDevice(c.req.raw, c.env);
  if (!receiver) return error(c, "device authentication failed", 401);
  const listed = await c.env.BUCKET.list({ prefix: `inbox/${receiver.relayDeviceId}/`, limit: 20, cursor: c.req.query("cursor") });
  const items = [];
  for (const object of listed.objects) {
    const manifest = await readJson(c.env, object.key);
    if (manifest && isManifest(manifest) && manifest.receiverRelayDeviceId === receiver.relayDeviceId && manifest.expiresAt > Math.floor(Date.now() / 1e3)) items.push(manifest);
  }
  return json(c, { items, cursor: listed.truncated ? listed.cursor : null });
});
app.get("/v1/transfers/:transferId/parts/:partNumber", async (c) => {
  const receiver = await authenticateDevice(c.req.raw, c.env);
  if (!receiver) return error(c, "device authentication failed", 401);
  const transferId = c.req.param("transferId");
  const partNumber = Number(c.req.param("partNumber"));
  if (!isTransferId(transferId) || !isFiniteInteger(partNumber, 1, MAX_PART_COUNT)) return error(c, "invalid part", 422);
  const manifest = await readManifest(c.env, receiver.relayDeviceId, transferId);
  if (!manifest) return error(c, "transfer not found", 404);
  if (!isManifest(manifest) || manifest.transferId !== transferId || manifest.receiverRelayDeviceId !== receiver.relayDeviceId || manifest.expiresAt <= Math.floor(Date.now() / 1e3)) {
    return error(c, "transfer expired", 410);
  }
  if (partNumber > manifest.partCount) return error(c, "part is outside transfer", 422);
  const fullPartSize = manifest.partSize + 16;
  const offset = (partNumber - 1) * fullPartSize;
  const length = partNumber === manifest.partCount ? manifest.ciphertextSize - offset : fullPartSize;
  if (length < 16 || offset < 0 || offset + length > manifest.ciphertextSize) return error(c, "invalid manifest range", 422);
  const object = await c.env.BUCKET.get(blobKey(receiver.relayDeviceId, transferId), { range: { offset, length } });
  if (!object) return error(c, "transfer blob not found", 404);
  return new Response(object.body, {
    headers: {
      "Content-Type": "application/octet-stream",
      "Content-Length": String(length),
      "Cache-Control": "no-store"
    }
  });
});
app.post("/v1/transfers/:transferId/ack", async (c) => {
  const receiver = await authenticateDevice(c.req.raw, c.env);
  if (!receiver) return error(c, "device authentication failed", 401);
  const transferId = c.req.param("transferId");
  if (!isTransferId(transferId)) return error(c, "invalid transfer id", 422);
  const previous = await readJson(c.env, acknowledgementKey(receiver.relayDeviceId, transferId));
  if (previous && previous.receipt.deliveredAt + ttlHours(c.env.DEFAULT_TTL_HOURS) * 3600 <= Date.now() / 1e3) {
    return error(c, "acknowledgement expired", 410);
  }
  const manifest = previous?.manifest ?? await readManifest(c.env, receiver.relayDeviceId, transferId);
  if (!manifest) return error(c, "transfer not found", 404);
  if (!isManifest(manifest) || manifest.transferId !== transferId || manifest.receiverRelayDeviceId !== receiver.relayDeviceId) {
    return error(c, "invalid stored manifest", 422);
  }
  if (!previous && manifest.expiresAt <= Math.floor(Date.now() / 1e3)) return error(c, "transfer expired", 410);
  const receipt = previous?.receipt ?? {
    version: 1,
    transferId,
    senderRelayDeviceId: manifest.senderRelayDeviceId,
    receiverRelayDeviceId: receiver.relayDeviceId,
    status: "delivered",
    deliveredAt: Math.floor(Date.now() / 1e3)
  };
  if (!previous) {
    await insertJson(c.env, acknowledgementKey(receiver.relayDeviceId, transferId), { manifest, receipt });
  } else if (!await c.env.BUCKET.head(inboxKey(receiver.relayDeviceId, transferId))) {
    return json(c, { transferId, status: "delivered" });
  }
  await insertJson(c.env, receiptKey(manifest.senderRelayDeviceId, transferId), receipt);
  await c.env.BUCKET.delete(blobKey(receiver.relayDeviceId, transferId));
  await c.env.BUCKET.delete(inboxKey(receiver.relayDeviceId, transferId));
  return json(c, { transferId, status: "delivered" });
});
app.get("/v1/receipts", async (c) => {
  const sender = await authenticateDevice(c.req.raw, c.env);
  if (!sender) return error(c, "device authentication failed", 401);
  const listed = await c.env.BUCKET.list({ prefix: `receipts/${sender.relayDeviceId}/`, limit: 20, cursor: c.req.query("cursor") });
  const items = [];
  for (const object of listed.objects) {
    const receipt = await readJson(c.env, object.key);
    if (receipt && receipt.senderRelayDeviceId === sender.relayDeviceId && receipt.deliveredAt + ttlHours(c.env.DEFAULT_TTL_HOURS) * 3600 > Date.now() / 1e3) items.push(receipt);
  }
  return json(c, { items, cursor: listed.truncated ? listed.cursor : null });
});
app.delete("/v1/receipts/:transferId", async (c) => {
  const sender = await authenticateDevice(c.req.raw, c.env);
  if (!sender) return error(c, "device authentication failed", 401);
  const transferId = c.req.param("transferId");
  if (!isTransferId(transferId)) return error(c, "invalid transfer id", 422);
  await c.env.BUCKET.delete(receiptKey(sender.relayDeviceId, transferId));
  return new Response(null, { status: 204 });
});
app.notFound((c) => error(c, "not found", 404));
function base64Url(bytes) {
  let binary = "";
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
}
function sameManifest(left, right) {
  return isManifest(left) && Object.keys(left).length === Object.keys(right).length && Object.keys(right).every((key) => left[key] === right[key]);
}
async function fetchRelay(request, env) {
  return app.fetch(request, env);
}

// src/worker.ts
var reject = (status) => new Response(null, { status, headers: { "Cache-Control": "no-store" } });
var isOpen = (ws) => ws.readyState === 1;
function safeClose(ws, code = 1e3, reason = "Disconnected") {
  try {
    ws.close(code, reason);
  } catch {
  }
}
function isWebSocketUpgrade(request) {
  return request.method === "GET" && request.headers.get("Upgrade")?.toLowerCase() === "websocket";
}
function forwardToHub(env, internalPath, headers) {
  if (!env.HUB) return Promise.resolve(reject(404));
  const hub = env.HUB.get(env.HUB.idFromName("hub"));
  return hub.fetch(`https://hub.internal${internalPath}`, { headers });
}
async function fetchUnifiedRelay(request, env) {
  const url = new URL(request.url);
  if (url.pathname === "/v1/host" || url.pathname === "/v1/phone") {
    if (url.protocol !== "https:" || url.search || request.headers.has("Origin") || !isWebSocketUpgrade(request)) {
      return reject(404);
    }
    const role = url.pathname === "/v1/host" ? "host" : "phone";
    const key = role === "host" ? env.HOST_KEY : env.PHONE_KEY;
    if (!verifyHexKey(request, key)) return reject(401);
    return forwardToHub(env, `/internal/desktop/${role}`, {
      Upgrade: "websocket",
      "X-Hinge-Internal-Scope": "legacy"
    });
  }
  if (url.pathname === "/v1/presence" && isWebSocketUpgrade(request)) {
    const device = await authenticateDevice(request, env);
    if (!device) return reject(401);
    return forwardToHub(env, "/internal/presence", {
      Upgrade: "websocket",
      "X-Hinge-Internal-Device": device.relayDeviceId
    });
  }
  if (url.pathname === "/v1/desktop/host" && isWebSocketUpgrade(request)) {
    const device = await authenticateDevice(request, env);
    if (!device) return reject(401);
    return forwardToHub(env, "/internal/desktop/host", {
      Upgrade: "websocket",
      "X-Hinge-Internal-Scope": device.relayDeviceId
    });
  }
  if (url.pathname === "/v1/desktop/phone" && isWebSocketUpgrade(request)) {
    const device = await authenticateDevice(request, env);
    if (!device) return reject(401);
    const target = url.searchParams.get("target") ?? "";
    if (!isSafeId(target)) return reject(422);
    if (!await readDevice(env, target)) return reject(404);
    return forwardToHub(env, "/internal/desktop/phone", {
      Upgrade: "websocket",
      "X-Hinge-Internal-Scope": target,
      "X-Hinge-Internal-Device": device.relayDeviceId
    });
  }
  return fetchRelay(request, env);
}
var HingeRelayHub = class extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    this.ctx.setWebSocketAutoResponse(new WebSocketRequestResponsePair("ping", "pong"));
  }
  async fetch(request) {
    const url = new URL(request.url);
    if (url.pathname === "/internal/presence") {
      const deviceId = request.headers.get("X-Hinge-Internal-Device") ?? "";
      if (!isSafeId(deviceId)) return reject(400);
      if (isWebSocketUpgrade(request)) {
        return this.acceptPresence(deviceId);
      }
      const peers = parseQueryPeers(url.searchParams.get("peers"));
      if (peers === null) return reject(422);
      const snapshot = await this.buildSnapshot(peers);
      return new Response(JSON.stringify({ serverTime: Date.now(), peers: snapshot }), {
        headers: { "Content-Type": "application/json", "Cache-Control": "no-store" }
      });
    }
    if (url.pathname === "/internal/desktop/host" || url.pathname === "/internal/desktop/phone") {
      const scope = request.headers.get("X-Hinge-Internal-Scope") ?? "";
      if (!scope) return reject(400);
      const isHost = url.pathname.endsWith("/host");
      return this.acceptDesktop(isHost, scope);
    }
    return reject(404);
  }
  async acceptPresence(deviceId) {
    for (const existing of this.ctx.getWebSockets(`p:${deviceId}`)) {
      safeClose(existing, 4e3, "Replaced by new connection");
    }
    const [client, server] = Object.values(new WebSocketPair());
    const now = Date.now();
    this.ctx.acceptWebSocket(server, ["presence", `p:${deviceId}`]);
    const attachment = { role: "presence", deviceId, connectedAt: now, lastSeen: now };
    server.serializeAttachment(attachment);
    const record = await this.touchPresence(deviceId, now);
    await this.broadcastPeerUpdate(deviceId, true, record);
    return new Response(null, { status: 101, webSocket: client });
  }
  acceptDesktop(isHost, scope) {
    const hostTag = `dh:${scope}`;
    const phoneTag = `dp:${scope}`;
    const host = this.ctx.getWebSockets(hostTag).find(isOpen);
    if (isHost && host) return reject(409);
    if (!isHost && !host) return reject(503);
    if (!isHost) {
      const hostAtt = host.deserializeAttachment();
      if (hostAtt.paired || this.ctx.getWebSockets(phoneTag).some(isOpen)) return reject(409);
    }
    const [client, server] = Object.values(new WebSocketPair());
    server.binaryType = "arraybuffer";
    const role = isHost ? "desktop-host" : "desktop-phone";
    const pairId = isHost ? crypto.randomUUID() : host.deserializeAttachment().pairId;
    this.ctx.acceptWebSocket(server, [role, isHost ? hostTag : phoneTag]);
    const attachment = { role, scope, pairId, paired: !isHost };
    server.serializeAttachment(attachment);
    if (!isHost) {
      const hostAtt = host.deserializeAttachment();
      host.serializeAttachment({ ...hostAtt, paired: true });
      try {
        host.send("ready");
        server.send("ready");
      } catch {
        safeClose(server);
        safeClose(host);
        return reject(503);
      }
    }
    return new Response(null, { status: 101, webSocket: client });
  }
  desktopPeer(ws, att) {
    const peerTag = att.role === "desktop-host" ? `dp:${att.scope}` : `dh:${att.scope}`;
    return this.ctx.getWebSockets(peerTag).find((other) => {
      if (!isOpen(other)) return false;
      const otherAtt = other.deserializeAttachment();
      return otherAtt.pairId === att.pairId;
    });
  }
  async touchPresence(deviceId, now) {
    const existing = await this.ctx.storage.get(`state:${deviceId}`);
    const next = existing ? { ...existing, lastSeen: now } : { relayDeviceId: deviceId, lastSeen: now, seq: 0, payload: null };
    await this.ctx.storage.put(`state:${deviceId}`, next);
    return next;
  }
  async buildSnapshot(peers) {
    const result = {};
    for (const peerId of peers) {
      const online = this.ctx.getWebSockets(`p:${peerId}`).some(isOpen);
      const record = await this.ctx.storage.get(`state:${peerId}`) ?? null;
      result[peerId] = buildSnapshotItem(online, record);
    }
    return result;
  }
  async setSubscriptions(deviceId, peers) {
    const prev = await this.ctx.storage.get(`subs:${deviceId}`) ?? [];
    for (const oldPeer of prev) {
      if (peers.includes(oldPeer)) continue;
      const watchers = await this.ctx.storage.get(`watch:${oldPeer}`) ?? [];
      const next = watchers.filter((id) => id !== deviceId);
      if (next.length) await this.ctx.storage.put(`watch:${oldPeer}`, next);
      else await this.ctx.storage.delete(`watch:${oldPeer}`);
    }
    for (const peer of peers) {
      const watchers = await this.ctx.storage.get(`watch:${peer}`) ?? [];
      if (!watchers.includes(deviceId)) {
        watchers.push(deviceId);
        await this.ctx.storage.put(`watch:${peer}`, watchers);
      }
    }
    await this.ctx.storage.put(`subs:${deviceId}`, peers);
  }
  async broadcastPeerUpdate(deviceId, online, record) {
    const watchers = await this.ctx.storage.get(`watch:${deviceId}`) ?? [];
    if (!watchers.length) return;
    const frame = formatPeerUpdate(deviceId, online, record);
    for (const watcher of watchers) {
      if (watcher === deviceId) continue;
      for (const ws of this.ctx.getWebSockets(`p:${watcher}`)) {
        if (!isOpen(ws)) continue;
        try {
          ws.send(frame);
        } catch {
        }
      }
    }
  }
  async webSocketMessage(ws, message) {
    const att = ws.deserializeAttachment();
    if (!att) {
      safeClose(ws);
      return;
    }
    if (att.role !== "presence") {
      const other = this.desktopPeer(ws, att);
      const isBinary = message instanceof ArrayBuffer && message.byteLength > 0 && message.byteLength <= MAX_DESKTOP_FRAME_BYTES;
      const isAck = att.role === "desktop-phone" && isDesktopAck(message);
      if (other && (isBinary || isAck)) {
        try {
          other.send(message);
          return;
        } catch {
        }
      }
      await this.webSocketClose(ws);
      return;
    }
    const presence = att;
    const parsed = parseHubMessage(message);
    if (!parsed) {
      try {
        ws.send(JSON.stringify({ type: "error", code: "invalid_message" }));
      } catch {
      }
      return;
    }
    const now = Date.now();
    ws.serializeAttachment({ ...presence, lastSeen: now });
    switch (parsed.type) {
      case "ping": {
        try {
          ws.send("pong");
        } catch {
        }
        break;
      }
      case "presence": {
        const current = await this.ctx.storage.get(`state:${presence.deviceId}`) ?? null;
        const { record, updated } = mergePresenceRecord(current, presence.deviceId, parsed.seq, parsed.payload, now);
        await this.ctx.storage.put(`state:${presence.deviceId}`, record);
        if (updated) await this.broadcastPeerUpdate(presence.deviceId, true, record);
        break;
      }
      case "subscribe": {
        await this.setSubscriptions(presence.deviceId, parsed.peers);
        const snapshot = await this.buildSnapshot(parsed.peers);
        ws.send(formatSnapshot(snapshot));
        break;
      }
      case "query": {
        const snapshot = await this.buildSnapshot(parsed.peers);
        ws.send(formatSnapshot(snapshot));
        break;
      }
      case "signal": {
        const targetSockets = this.ctx.getWebSockets(`p:${parsed.to}`).filter(isOpen);
        let delivered = false;
        if (targetSockets.length) {
          const frame = formatSignal(presence.deviceId, parsed.signalId, parsed.payload);
          for (const target of targetSockets) {
            try {
              target.send(frame);
              delivered = true;
            } catch {
            }
          }
        }
        ws.send(formatSignalAck(parsed.signalId, delivered));
        break;
      }
    }
  }
  async webSocketClose(ws) {
    const att = ws.deserializeAttachment();
    safeClose(ws);
    if (!att) return;
    if (att.role !== "presence") {
      const other = this.desktopPeer(ws, att);
      if (other) safeClose(other);
      return;
    }
    const presence = att;
    const stillOnline = this.ctx.getWebSockets(`p:${presence.deviceId}`).some((s) => s !== ws && isOpen(s));
    if (!stillOnline) {
      const record = await this.touchPresence(presence.deviceId, Date.now());
      await this.broadcastPeerUpdate(presence.deviceId, false, record);
    }
  }
  async webSocketError(ws) {
    await this.webSocketClose(ws);
  }
};
var worker_default = {
  fetch: (request, env, _ctx) => fetchUnifiedRelay(request, env),
  scheduled: (_event, env) => cleanupExpired(env)
};
export {
  HingeRelayHub,
  worker_default as default,
  fetchUnifiedRelay
};
