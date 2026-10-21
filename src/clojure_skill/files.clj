(ns clojure-skill.files
  "Clojure source file identification and traversal.

  Kept free of cljfmt and timbre so that outline and find start without paying
  their load cost."
  (:require [babashka.fs :as fs]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def extensions
  "File extensions this skill treats as Clojure source."
  #{"clj" "cljs" "cljc" "cljd" "bb" "lpy" "edn"})

(def ignored-dirs
  #{"node_modules" "target" ".git" ".cpcache" ".shadow-cljs" ".lsp" ".clj-kondo"
    "build" ".dart_tool" ".cljd" "out"})

(defn- babashka-shebang?
  "Whether the file's first line is a Babashka shebang.

  A read error propagates rather than reading as \"not Clojure\": treating an
  unreadable script as out of scope would make the repair hook skip the very file
  it exists to protect."
  [file-path]
  (when (fs/regular-file? file-path)
    (with-open [r (io/reader (fs/file file-path))]
      ;; a bounded read: an extensionless binary may have no newline at all
      (let [buf (char-array 256)
            n (.read r buf)]
        (when (pos? n)
          (boolean (re-matches #"^#!/[^\s]+/(bb|env\s{1,3}bb)(\s.*)?$"
                               (or (first (str/split-lines (String. buf 0 n))) ""))))))))

(defn with-line-endings-of
  "updated with CRLF restored when source used it. rewrite-clj normalises CRLF
  to LF, so without this an edit to one form rewrites every line."
  [source updated]
  (if (str/includes? source "\r\n")
    (str/replace updated #"\r?\n" "\r\n")
    updated))

(defn extension
  "Lower-cased extension of path, or nil when it has none."
  [path]
  (some-> (fs/extension path) str/lower-case))

(defn clojure-file?
  "Whether path is Clojure source, by extension or Babashka shebang."
  [path]
  (boolean
   (when path
     (or (contains? extensions (extension path))
         (babashka-shebang? path)))))

(defn- skipped-dir?
  "A directory below the one being walked that holds build output, dependencies,
  or another git checkout (a worktree or submodule would repeat every match)."
  [dir]
  (or (contains? ignored-dirs (str (fs/file-name dir)))
      (fs/exists? (fs/path dir ".git"))))

(defn- walk [root]
  (let [found (volatile! [])]
    (fs/walk-file-tree root
                       {:follow-links true
                        :pre-visit-dir (fn [dir _]
                                         (if (and (not= dir root) (skipped-dir? dir))
                                           :skip-subtree
                                           :continue))
                        :visit-file (fn [file _]
                                      (when (if (extension file)
                                              (contains? extensions (extension file))
                                              (try (babashka-shebang? file) (catch Exception _ false)))
                                        (vswap! found conj file))
                                      :continue)
                        ;; a symlink loop or an unreadable entry is skipped, not fatal
                        :visit-file-failed (fn [_ _] :continue)})
    @found))

(defn source-files
  "Clojure source files under paths.

  A path given explicitly is used even when its extension is unknown. Throws on
  a path that does not exist, because an empty result would otherwise read as
  \"nothing matched\" when the real answer is \"you named the wrong path\"."
  [paths]
  (->> paths
       (mapcat (fn [p]
                 (cond
                   (fs/directory? p) (walk (fs/path p))
                   (fs/exists? p) [(fs/path p)]
                   :else (throw (ex-info (str "no such file or directory: " p) {:path p})))))
       (map (comp str fs/normalize))
       distinct))
