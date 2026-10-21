# Hand-written codemods with rewrite-clj

When `replace` is not enough and you write your own codemod with `rewrite-clj.zip`:

- A string literal that spans lines has tag `:multi-line`, not `:token`. Test
  `(#{:token :multi-line} (z/tag loc))`, or multi-line docstrings are silently skipped
- `z/next` and `z/right` skip comments, so `z/find` / `z/find-tag` moved by them
  never reach one, and `z/of-string` starts past any leading comments. To visit
  comments, start from `(z/leftmost* (z/of-string s))` and move with `z/next*`
- A `:comment` node includes its trailing newline. `z/remove` also removes the
  indentation around it; `z/remove*` does not. For a comment at the end of a line
  `z/remove` still joins the next line onto it — use the helper below
- `def` has a docstring only in `(def name "doc" value)`. In `(def name "text")`
  the string is the value — check that a form follows it before treating it as a docstring
- Commit before running it, then read the whole `git diff`. Removing an
  end-of-line comment rewrites the line, so check a removal-only codemod with
  `git diff --word-diff=porcelain | grep '^+[^+]'`, which must print nothing

```clojure
(require '[rewrite-clj.zip :as z] '[rewrite-clj.node :as n])

(defn remove-comment [loc]              ; loc is at a :comment node
  (let [before (->> (iterate z/left* (z/left* loc))
                    (drop-while #(= :whitespace (some-> % z/tag)))
                    first)]
    (if (contains? #{:newline :comment nil} (some-> before z/tag))
      (z/remove loc)                    ; on its own line
      (-> loc (z/replace* (n/newlines 1)) z/left* z/remove*))))
```
