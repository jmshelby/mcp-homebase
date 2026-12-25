# Writing a connector

A connector is a function. It gets its settings and returns a map:

```clojure
(ns my.connectors.garage
  (:require [homebase.connector :refer [user-error]]))

(defn create [{:keys [door-address]}]
  {:name "Garage"
   :instructions "Optional. Tells the AI how to use these tools."
   :tools [{:name "door_state"
            :description "Says whether the garage door is open."
            :annotations {:readOnlyHint true}
            :handler (fn [_] {:state "closed"})}
           {:name "set_door"
            :description "Opens or closes the garage door."
            :input-schema {:properties {:open {:type "boolean"}} :required ["open"]}
            :annotations {:destructiveHint true}
            :handler (fn [{:keys [open]}]
                       (when-not door-address (throw (user-error "The door is not set up.")))
                       {:open open})}]
   :health (fn [] {:ok true})
   :close (fn [])})
```

Add it to the config, restart, and it is at `/garage/mcp`:

```clojure
:connectors {"garage" {:create my.connectors.garage/create
                       :door-address "10.0.0.9"}}
```

The namespace must be in the jar: add it under `src/homebase/connectors/`, list
it in `build.clj`, and build.

## What each part means

- **`:handler`** gets the arguments as a map with keyword keys, already checked
  against `:input-schema`. Return a string, or data to send as JSON. Handlers
  can run at the same time, so guard anything shared.
- **`:input-schema`** is JSON Schema. Types, `required`, `enum`, `pattern` and
  length and size limits are checked. Unknown arguments are refused.
- **`:untrusted true`** labels the result as other people's words. Use it
  whenever a result could contain text you did not write.
- **`user-error`** makes an error whose message the AI sees. Any other exception
  shows a generic message, so private details do not leak.
- **`:health`** and **`:close`** are optional. `homebase status` calls `:health`.

HTTPS, sign-in, tokens and the MCP protocol are handled for you. A token for one
connector does not work for another.

## When to use a separate program instead

Connectors share one process, so each can reach the others' secrets. For another
language, or for something you trust less, run it as its own service and have
your proxy send its path there. It then needs its own sign-in.
