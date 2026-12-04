/**
 * Copyright (c) 2020 Andrey Antukh <niwi@niwi.nz>
 * Copyright (c) 2012-2020 Timo Hausmann
 *
 * Permission is hereby granted, free of charge, to any person
 * obtaining a copy of this software and associated documentation
 * files (the "Software"), to deal in the Software without
 * restriction, including without limitation the rights to use, copy,
 * modify, merge, publish, distribute, sublicense, and/or sell copies
 * of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be
 * included in all copies or substantial portions of the Software.  THE
 * SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS
 * OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF
 * MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
 * NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS
 * BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN
 * ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN
 * CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 **/

/**
 * Changes to the original code:
 * - Use ES6+.
 * - Add the Node class for manage childs.
 * - Use generators where is possible.
 * - Keep the nodes by id and remove them in place.
 **/

"use strict";

goog.provide("app.util.quadtree");
goog.require("cljs.core");

goog.scope(function() {
  const self = app.util.quadtree;
  const seq = cljs.core.seq;
  const first = cljs.core.first;
  const next = cljs.core.next;

  class Node {
    constructor(id, bounds, data) {
      this.id = id;
      this.bounds = bounds;
      this.data = data;
    }
  }

  class Quadtree {
    constructor(bounds, maxObjects, maxLevels, level) {
      this.maxObjects = maxObjects || 10;
      this.maxLevels = maxLevels || 4;

      this.level = level || 0;
      this.bounds = bounds;

      this.objects = new Set();
      this.indexes = [];
    }

    split() {
      const nextLevel   = this.level + 1;
      const subWidth    = this.bounds.width/2;
      const subHeight   = this.bounds.height/2;
      const x           = this.bounds.x;
      const y           = this.bounds.y;

      //top right node
      this.indexes[0] = new Quadtree({
        x       : x + subWidth,
        y       : y,
        width   : subWidth,
        height  : subHeight
      }, this.maxObjects, this.maxLevels, nextLevel);

      //top left node
      this.indexes[1] = new Quadtree({
        x       : x,
        y       : y,
        width   : subWidth,
        height  : subHeight
      }, this.maxObjects, this.maxLevels, nextLevel);

      //bottom left node
      this.indexes[2] = new Quadtree({
        x       : x,
        y       : y + subHeight,
        width   : subWidth,
        height  : subHeight
      }, this.maxObjects, this.maxLevels, nextLevel);

      //bottom right node
      this.indexes[3] = new Quadtree({
        x       : x + subWidth,
        y       : y + subHeight,
        width   : subWidth,
        height  : subHeight
      }, this.maxObjects, this.maxLevels, nextLevel);
    }

    *getIndexes(rect) {
      const verticalMidpoint    = this.bounds.x + (this.bounds.width/2);
      const horizontalMidpoint  = this.bounds.y + (this.bounds.height/2);

      const startIsNorth = rect.y < horizontalMidpoint;
      const startIsWest  = rect.x < verticalMidpoint;
      const endIsEast    = rect.x + rect.width > verticalMidpoint;
      const endIsSouth   = rect.y + rect.height > horizontalMidpoint;

      //top-right quad
      if (startIsNorth && endIsEast) {
        yield this.indexes[0];
      }

      //top-left quad
      if (startIsWest && startIsNorth) {
        yield this.indexes[1]
      }

      //bottom-left quad
      if (startIsWest && endIsSouth) {
        yield this.indexes[2];
      }

      //bottom-right quad
      if (endIsEast && endIsSouth) {
        yield this.indexes[3];
      }
    }

    insert(node) {
      //if we have subindexes, call insert on matching subindexes
      if (this.indexes.length > 0) {
        for (const index of this.getIndexes(node.bounds)) {
          index.insert(node);
        }
      } else {
        //otherwise, store object here
        this.objects.add(node);

        // max objects reached
        if (this.objects.size > this.maxObjects
            && this.level < this.maxLevels) {

          //split if we don't already have subindexes
          if (this.indexes.length === 0) {
            this.split();
          }

          //add all objects to their corresponding subnode
          for (const obj of this.objects) {
            for (const index of this.getIndexes(obj.bounds)) {
              index.insert(obj);
            }
          }

          this.objects = new Set();
        }
      }
    }

    remove(node) {
      if (this.indexes.length > 0) {
        for (const index of this.getIndexes(node.bounds)) {
          index.remove(node);
        }
      } else {
        this.objects.delete(node);
      }
    }

    count() {
      if (this.indexes.length === 0) {
        return this.objects.size;
      } else {
        let sum = 0;
        for (const index of this.indexes) {
          sum += index.count();
        }

        return sum;
      }
    }

    *search(rect) {
      if (this.indexes.length === 0) {
        yield* this.objects;
      } else {
        for (const index of this.getIndexes(rect)) {
          yield* index.search(rect);
        }
      }
    }

    clear() {
      this.objects = new Set();
      this.indexes = [];
    }
  }

  self.create = function(rect) {
    const index = new Quadtree(rect, 10, 4, 0);
    index.nodes = new Map();
    return index;
  };

  // Inserting an id that is already in the index replaces its node.
  self.insert = function(index, id, bounds, data) {
    self.remove(index, id);
    const node = new Node(id, bounds, data);
    index.nodes.set(String(id), node);
    index.insert(node);
    return index;
  };

  self.clear = function(index) {
    index.clear();
    index.nodes.clear();
    return index;
  };

  self.search = function*(index, rect) {
    const tmp = new Set();
    for (const item of index.search(rect)) {
      if (!tmp.has(item)) {
        tmp.add(item);
        yield item;
      }
    }
  };

  // Removes in place and returns the same index.
  self.remove = function(index, id) {
    const key = String(id);
    const node = index.nodes.get(key);
    if (node !== undefined) {
      index.nodes.delete(key);
      index.remove(node);
    }
    return index;
  };

  // Removes in place every id of the `ids` collection and returns the
  // same index.
  self.remove_all = function(index, ids) {
    for (let s = seq(ids); s != null; s = next(s)) {
      self.remove(index, first(s));
    }
    return index;
  };

});
